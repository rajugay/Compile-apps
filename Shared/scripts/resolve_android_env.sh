#!/usr/bin/env bash
set -euo pipefail
# Usage: resolve_android_env.sh <detect.json>
JSON_FILE="${1:-}"
if [ -z "$JSON_FILE" ] || [ ! -f "$JSON_FILE" ]; then
  echo "Usage: resolve_android_env.sh <detect.json>" >&2
  exit 2
fi
export DETECT_JSON="$JSON_FILE"
python3 - <<'PY'
import os, json
info=json.load(open(os.environ['DETECT_JSON']))
agp=info.get('agp_version') or ''
gradle=info.get('gradle_version') or ''
compile_sdk=info.get('compile_sdk') or '34'
build_tools=info.get('build_tools') or ''
ndk=info.get('ndk_version') or ''
java=info.get('java_required') or '17'
def vt(v):
    try: return tuple(int(x) for x in v.split('.')[:3])
    except: return (0,)
agp_t=vt(agp)
gradle_t=vt(gradle)

# java for build
java_build=java
if agp_t>=(8,0,0) or gradle_t>=(8,0,0): java_build='17'
elif agp_t>=(7,0,0): java_build='11'
elif agp_t>(0,0,0): java_build='8'
else: java_build=java or '17'

# sdkmanager needs 17+
java_tools='17'

# build tools default
bt_map={'36':'36.0.0','35':'35.0.0','34':'34.0.0','33':'33.0.1','32':'32.0.0','31':'31.0.0','30':'30.0.3','29':'29.0.3','28':'28.0.3'}
if not build_tools and str(compile_sdk) in bt_map: build_tools=bt_map[str(compile_sdk)]
if not build_tools and compile_sdk: build_tools=f"{compile_sdk}.0.0"

# Minor compileSdk (e.g. compileSdk=37 + compileSdkMinor=1 -> platform
# android-37.1): some libraries require the minor platform (AAR metadata
# check). Emit the dotted form for sdkmanager; build-tools stay major-based.
minor = str(info.get('compile_sdk_minor') or '')
compile_sdk_out = f"{compile_sdk}.{minor}" if minor else str(compile_sdk)

# NDK: install only when the project explicitly declares one.
# Installing an NDK for a pure-Java project breaks AGP 2.x, which then tries
# to run StripDebugSymbol with a toolchain layout it does not understand.
ndk_install=''
ndk_path_env=''
if ndk:
    ndk_install = ndk
    ndk_path_env = ndk

print(f"JAVA_BUILD={java_build}")
print(f"JAVA_TOOLS={java_tools}")
print(f"COMPILE_SDK={compile_sdk_out}")
print(f"BUILD_TOOLS={build_tools}")
print(f"NDK_INSTALL={ndk_install}")
print(f"NDK_PATH_ENV={ndk_path_env}")
PY
