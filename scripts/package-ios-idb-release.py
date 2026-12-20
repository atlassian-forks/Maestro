#!/usr/bin/env python3
"""Package the iOS host patch while preserving the validated Atlassian.5 native resources."""
import argparse
import copy
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import stat
import tarfile
import zipfile

BASE_SHA256 = '47512811977d0f4eb07f961c7275b7c20801a65215b0bcbe5a00441705f0be64'
IDB_SHA256 = '0c6712efea15926e163160bce2295c02a01dd26b2e488089536e2f18028c4c3a'
DRIVER = 'maestro/lib/maestro-ios-driver.jar'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def compiled(name):
    return name.endswith('.class') or name.endswith('.kotlin_module')


def merge_driver(original, built):
    result = io.BytesIO()
    with zipfile.ZipFile(io.BytesIO(original)) as base, zipfile.ZipFile(built) as source:
        required = {'util/IOSRecordingOptions.class', 'util/IdbScreenRecorder.class'}
        if not required.issubset(source.namelist()):
            raise ValueError('Build the updated maestro-ios-driver JAR first')
        with zipfile.ZipFile(result, 'w', compression=zipfile.ZIP_DEFLATED) as output:
            for entry in base.infolist():
                if not compiled(entry.filename):
                    output.writestr(copy.copy(entry), base.read(entry))
            for entry in source.infolist():
                if compiled(entry.filename):
                    output.writestr(copy.copy(entry), source.read(entry))
        with zipfile.ZipFile(io.BytesIO(result.getvalue())) as output:
            resources = {n: sha(base.read(n)) for n in base.namelist() if not compiled(n)}
            assert all(sha(output.read(n)) == digest for n, digest in resources.items())
    return result.getvalue(), resources


def add_idb(output, archive):
    with tarfile.open(archive, 'r:gz') as source:
        for member in source:
            path = PurePosixPath(member.name)
            if path.is_absolute() or '..' in path.parts:
                raise ValueError(f'Unsafe archive entry: {member.name}')
            if str(path) == '.':
                continue
            name = 'maestro/lib/idb/' + str(path)
            entry = zipfile.ZipInfo(name + ('/' if member.isdir() else ''))
            entry.create_system = 3
            entry.compress_type = zipfile.ZIP_DEFLATED
            if member.isdir():
                entry.external_attr = ((stat.S_IFDIR | member.mode) << 16) | 0x10
                data = b''
            elif member.isfile():
                entry.external_attr = (stat.S_IFREG | member.mode) << 16
                data = source.extractfile(member).read()
            else:
                raise ValueError(f'Unsupported archive entry type: {member.name}')
            output.writestr(entry, data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ['base-zip', 'driver-jar', 'idb-archive', 'idb-license', 'output', 'source-commit']:
        parser.add_argument('--' + name, required=True)
    args = parser.parse_args()
    base_bytes = Path(args.base_zip).read_bytes()
    if sha(base_bytes) != BASE_SHA256:
        raise ValueError('Unexpected base distribution checksum')
    if sha(Path(args.idb_archive).read_bytes()) != IDB_SHA256:
        raise ValueError('Unexpected idb v1.8.0 archive checksum')
    target = Path(args.output)
    if target.exists():
        raise FileExistsError('Refusing to overwrite an existing release archive')
    with zipfile.ZipFile(io.BytesIO(base_bytes)) as base:
        driver, resources = merge_driver(base.read(DRIVER), args.driver_jar)
        manifest = {
            'sourceCommit': args.source_commit,
            'baseRelease': 'cli-2.8.0-atlassian.5',
            'baseDistributionSha256': BASE_SHA256,
            'idbRelease': 'v1.8.0', 'idbArchiveSha256': IDB_SHA256,
            'compiledDriverJarSha256': sha(Path(args.driver_jar).read_bytes()),
            'packagedDriverJarSha256': sha(driver),
            'unchangedDriverResources': resources,
        }
        with zipfile.ZipFile(target, 'w', compression=zipfile.ZIP_DEFLATED) as output:
            for entry in base.infolist():
                output.writestr(copy.copy(entry), driver if entry.filename == DRIVER else base.read(entry))
            add_idb(output, args.idb_archive)
            output.write(args.idb_license, 'maestro/lib/idb/LICENSE')
            output.writestr('maestro/atlassian-release.json', json.dumps(manifest, indent=2))
        with zipfile.ZipFile(target) as output:
            for entry in base.infolist():
                if entry.filename != DRIVER:
                    assert output.read(entry.filename) == base.read(entry), entry.filename
            assert output.getinfo('maestro/lib/idb/sim-video').external_attr >> 16 & 0o111
    digest = sha(target.read_bytes())
    target.with_name(target.name + '.sha256').write_text(f'{digest}  {target.name}\n')
    print(f'{digest}  {target}')
    print(f'Preserved {len(resources)} driver resources and every other base distribution entry')


if __name__ == '__main__':
    main()
