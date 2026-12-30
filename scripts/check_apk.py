#!/usr/bin/env python3
# Modified for EddyDesk by Edeys, 2026. See NOTICE for upstream credits.
"""Inspect shipped ELF files, CA bundles and private files, including Chaquopy's nested archives.

Usage: python3 scripts/check_apk.py app.apk [--require-16k] [--require-libs libA.so,libB.so]
A passing static check is necessary, but does not replace a 16 KiB device test.
"""
import argparse
import base64
import hashlib
import io
import json
import re
import struct
import zipfile

# SHA-256 of roots whose trust exposes leaked eMudhra intermediate keys
# (CVE-2026-144304). Same list as the upstream SDK's COMPROMISED_ROOTS: Android
# never updates these bundles, so an APK must not ship them.
COMPROMISED_ROOTS = {
    '86a1ecba089c4a8d3bbe2734c612ba341d813e043cf9e8a862cd5c57a36bbe6b': 'emSign ECC Root CA - G3',
    'd7a7a0fb5d7e2731d771e9484ebcdef71d5f0c3e0a2948782bc83ee0ea699ef4': 'Comodo AAA Services root',
}
CERTIFICATE = re.compile(rb'-----BEGIN CERTIFICATE-----(.+?)-----END CERTIFICATE-----', re.S)


def inspect(name, data):
    if data[:4] != b'\x7fELF':
        return None
    bits = data[4]
    endian = '<' if data[5] == 1 else '>'
    if bits == 2:
        offset = struct.unpack_from(endian+'Q',data,32)[0]
        size, count = struct.unpack_from(endian+'HH',data,54)
        fmt, align_index = endian+'IIQQQQQQ', 7
    else:
        offset = struct.unpack_from(endian+'I',data,28)[0]
        size, count = struct.unpack_from(endian+'HH',data,42)
        fmt, align_index = endian+'IIIIIIII', 7
    aligns=[]
    for i in range(count):
        ph=struct.unpack_from(fmt,data,offset+i*size)
        if ph[0] == 1:
            aligns.append(ph[align_index])
    return {'name':name,'bits':64 if bits==2 else 32,'load_alignment':min(aligns) if aligns else 0}


def scan(archive, prefix=''):
    found=[]
    with zipfile.ZipFile(archive) as package:
        for name in package.namelist():
            if '.so' in name.rsplit('/',1)[-1]:
                result=inspect(prefix+name,package.read(name))
                if result:found.append(result)
            elif name.endswith('.imy'):
                content=io.BytesIO(package.read(name))
                if zipfile.is_zipfile(content):
                    found.extend(scan(content,prefix+name+'!'))
    return found


PRIVATE_NAMES = {
    'sdk_token', 'muse_token.txt', 'identity.json', 'pairing.json', 'android-sdk-report.json',
    'w600k_mbf.onnx', 'local.properties', 'local_config.js', 'cookies', '.env',
}
SDK_TOKEN = re.compile(rb'mgst_[A-Za-z0-9_-]{40,}')


def private_entries(archive, prefix=''):
    """Report entry paths only, including Python bytecode in nested Chaquopy archives."""
    with zipfile.ZipFile(archive) as package:
        for name in package.namelist():
            lower = name.lower()
            if (lower.rsplit('/', 1)[-1] in PRIVATE_NAMES or lower.startswith('androidtv/tests/')
                    or lower.endswith(('.jks', '.p12', '.pfx', '.keystore', '.dpapi', '.pcm', '.sqlite'))):
                yield prefix + name
                continue
            data = package.read(name)
            if lower.endswith('.imy') and zipfile.is_zipfile(io.BytesIO(data)):
                yield from private_entries(io.BytesIO(data), prefix + name + '!')
            elif SDK_TOKEN.search(data):
                yield prefix + name


def scan_roots(archive, prefix=''):
    """Map each shipped CA bundle to the compromised roots it trusts."""
    bundles={}
    with zipfile.ZipFile(archive) as package:
        for name in package.namelist():
            if name.endswith('.pem'):
                prints=[hashlib.sha256(base64.b64decode(body)).hexdigest()
                        for body in CERTIFICATE.findall(package.read(name))]
                if prints:bundles[prefix+name]=[COMPROMISED_ROOTS[v] for v in prints if v in COMPROMISED_ROOTS]
            elif name.endswith('.imy'):
                content=io.BytesIO(package.read(name))
                if zipfile.is_zipfile(content):
                    bundles.update(scan_roots(content,prefix+name+'!'))
    return bundles


# ELF class and machine each ABI directory must hold.
ABI_ELF={'arm64-v8a':(2,183),'armeabi-v7a':(1,40),'x86':(1,3),'x86_64':(2,62)}


def elf_problem(data, abi):
    """Why data is not a complete shared library for abi, or None. Catches empty, garbage, wrong-ABI and cut-off files."""
    if len(data)<64 or data[:4]!=b'\x7fELF':return 'not an ELF file'
    endian='<' if data[5]==1 else '>'
    if abi in ABI_ELF and (data[4],struct.unpack_from(endian+'H',data,18)[0])!=ABI_ELF[abi]:return 'wrong class or machine for '+abi
    if struct.unpack_from(endian+'H',data,16)[0]!=3:return 'not a shared object'
    if data[4]==2:
        shoff=struct.unpack_from(endian+'Q',data,40)[0]; shsize,shnum=struct.unpack_from(endian+'HH',data,58)
    else:
        shoff=struct.unpack_from(endian+'I',data,32)[0]; shsize,shnum=struct.unpack_from(endian+'HH',data,46)
    if shnum and shoff+shsize*shnum>len(data):return 'truncated'
    return None


def missing_libraries(archive, required):
    """lib/<abi>/<name> entries that an ABI of the package lacks or holds as a damaged file; no ABI at all counts as missing."""
    with zipfile.ZipFile(archive) as package:
        names=set(package.namelist())
        abis=sorted({parts[1] for parts in (name.split('/') for name in names) if len(parts)==3 and parts[0]=='lib'})
        if not abis:return ['lib/<abi>/'+name for name in required]
        return ['lib/%s/%s'%(abi,name) for abi in abis for name in required
                if 'lib/%s/%s'%(abi,name) not in names or elf_problem(package.read('lib/%s/%s'%(abi,name)),abi)]


def main():
    parser=argparse.ArgumentParser(); parser.add_argument('apk'); parser.add_argument('--require-16k',action='store_true')
    parser.add_argument('--require-libs',default='',help='comma separated library names every ABI must carry')
    args=parser.parse_args()
    required=[name for name in args.require_libs.split(',') if name]
    missing=missing_libraries(args.apk,required) if required else []
    private = list(private_entries(args.apk))
    libraries=scan(args.apk)
    blocked=[v for v in libraries if v['bits']==64 and v['load_alignment']<16384]
    bundles=scan_roots(args.apk)
    compromised={name:roots for name,roots in bundles.items() if roots}
    print(json.dumps({'native_libraries':len(libraries),'alignment_16k':not blocked,'incompatible_64bit':blocked,
                      'ca_bundles':len(bundles),'compromised_roots':compromised,'missing_libraries':missing,'private_entries':private},indent=2))
    # No bundle at all means the layout changed and nothing was checked.
    if private or not libraries or not bundles or compromised or missing or args.require_16k and blocked:raise SystemExit(1)

if __name__=='__main__':main()
