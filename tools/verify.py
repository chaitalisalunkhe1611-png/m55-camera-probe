#!/usr/bin/env python3
"""Source-only repository, XML and JNI checks. With an APK also check shipped arm64 ELFs."""
import os
import re
import struct
import subprocess
import sys
import tempfile
from pathlib import Path
from xml.etree import ElementTree
from zipfile import ZipFile


def require(ok, message):
    if not ok:
        if os.environ.get('GITHUB_ACTIONS'):
            print('::error::' + message.splitlines()[0].replace('%', '%25'))
        raise SystemExit(message)


def check_sources():
    files = subprocess.check_output(['git', 'ls-files', '-z', '--cached', '--others', '--exclude-standard']).decode()
    for name in files.split('\0'):
        if not name or not Path(name).is_file():
            continue
        data = Path(name).read_bytes()
        require(b'\0' not in data, f'Binary file: {name}')
        data.decode('utf-8')
        if name.endswith('.xml'):
            ElementTree.fromstring(data)
    manifest = ElementTree.parse('app/src/main/AndroidManifest.xml')
    permissions = {node.get('{http://schemas.android.com/apk/res/android}name')
                   for node in manifest.findall('uses-permission')}
    require({'android.permission.CAMERA', 'android.permission.RECORD_AUDIO'} <= permissions, 'Missing permission')
    require('com.m55.camera.night.**' in Path('app/proguard-rules.pro').read_text(), 'Missing JNI keep rule')
    print('Source text, XML, permissions and JNI keep rule OK')


def check_jni():
    root = Path('night-processor/src/main')
    expected, actual = {}, {}
    jni_type = {'Int': 'jint', 'Long': 'jlong', 'Float': 'jfloat', 'Boolean': 'jboolean', 'Unit': 'void',
                'ByteBuffer': 'jobject', 'Bitmap': 'jobject', 'FloatArray': 'jfloatArray', 'IntArray': 'jintArray'}
    for path in root.rglob('*.kt'):
        source = path.read_text()
        if 'external fun' not in source:
            continue
        pkg = re.search(r'package ([\w.]+)', source)[1].replace('.', '_')
        owner = re.search(r'(?:class|object) (\w+)', source)[1]
        declarations = re.findall(r'external fun (\w+)\(([^)]*)\)(?:: (\w+))?', source)
        require(len(declarations) == source.count('external fun'), f'Unparsed JNI declaration in {path}')
        for name, args, ret in declarations:
            key = f'Java_{pkg}_{owner}_{name}'
            params = [jni_type[t] for t in re.findall(r':\s*(\w+)', args)]
            require(key not in expected, f'Duplicate JNI method {key}')
            expected[key] = [jni_type[ret or 'Unit'], 'JNIEnv*', 'jobject', *params]
    for path in root.rglob('*.cpp'):
        source = path.read_text()
        definitions = re.findall(r'JNIEXPORT\s+(\w+)\s+JNICALL\s+(Java_\w+)\s*\(([^)]*)\)', source)
        require(len(definitions) == source.count('JNIEXPORT'), f'Unparsed JNI symbol in {path}')
        for ret, name, args in definitions:
            require(name not in actual, f'Duplicate JNI symbol {name}')
            actual[name] = [ret, *(a.strip().split()[0] for a in args.split(','))]
    require(expected and expected == actual, f'JNI mismatch:\n{expected}\n{actual}')
    print(f'{len(actual)} matching JNI names, argument lists and return types')
    return set(expected)


def check_apk(apk, symbols):
    with ZipFile(apk) as archive:
        libs = {n for n in archive.namelist() if n.startswith('lib/') and n.endswith('.so')}
        require('lib/arm64-v8a/libm55_night.so' in libs, 'Missing M55 library')
        for name in sorted(libs):
            require(name.startswith('lib/arm64-v8a/'), f'Unexpected ABI: {name}')
            data = archive.read(name)
            require(data[:6] == b'\x7fELF\x02\x01' and struct.unpack_from('<H', data, 18)[0] == 183,
                    f'Not arm64: {name}')
            phoff = struct.unpack_from('<Q', data, 32)[0]
            stride, count = struct.unpack_from('<HH', data, 54)
            segments = [struct.unpack_from('<IIQQQQQQ', data, phoff+i*stride) for i in range(count)]
            loads = [s for s in segments if s[0] == 1]
            require(loads and all(s[7] >= 16384 and (s[2]-s[3]) % 16384 == 0 for s in loads),
                    f'Non-16 KB PT_LOAD in {name}')
            print(f'{name}: {len(loads)} aligned LOAD segments')
            if name.endswith('/libm55_night.so'):
                with tempfile.NamedTemporaryFile() as binary:
                    binary.write(data)
                    binary.flush()
                    exported = subprocess.check_output(['readelf', '--dyn-syms', '--wide', binary.name], text=True)
                    require(set(re.findall(r'\bJava_\w+', exported)) == symbols, 'APK JNI exports mismatch')


if __name__ == '__main__':
    check_sources()
    jni = check_jni()
    if len(sys.argv) == 2:
        check_apk(sys.argv[1], jni)
