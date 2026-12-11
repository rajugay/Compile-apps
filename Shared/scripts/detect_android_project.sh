#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="${1:-}"
if [ -z "$PROJECT_DIR" ]; then
  echo "Usage: detect_android_project.sh <project-dir>" >&2
  exit 2
fi
if [ ! -d "$PROJECT_DIR" ]; then
  echo "ERROR: project dir not found: $PROJECT_DIR" >&2
  exit 2
fi

PROJECT_DIR="$(cd "$PROJECT_DIR" && pwd)"
export PROJECT_DIR

python3 - <<'PY'
import os, json, re, glob

p = os.environ['PROJECT_DIR']
def read(path):
    try:
        with open(path,'r',errors='ignore') as f: return f.read()
    except: return ''

def exists(*parts): return os.path.exists(os.path.join(p,*parts))
def find_one(pattern):
    hits = glob.glob(os.path.join(p, pattern), recursive=True)
    # prefer shallowest
    hits.sort(key=lambda x:(x.count(os.sep), len(x)))
    return hits[0] if hits else ''

info = {
  'project_dir': p,
  'type': 'unknown',
  'build_system': None,
  'android_root': None,
  'module': None,
  'gradle_wrapper': None,
  'gradle_version': None,
  'agp_version': None,
  'kotlin_version': None,
  'compile_sdk': None,
  'compile_sdk_minor': None,
  'target_sdk': None,
  'min_sdk': None,
  'build_tools': None,
  'ndk_version': None,
  'java_required': None,
  'has_gradlew': False,
  'has_spaces_in_path': (' ' in p),
  'manifest': None,
  'application_id': None,
  'build_variants': ['debug','release'],
  'notes': []
}

# detect android root
candidates = []
# direct gradle
for name in ('gradlew','gradlew.bat','settings.gradle','settings.gradle.kts','build.gradle','build.gradle.kts'):
    if exists(name): candidates.append(p)
# common nested roots
for sub in ('android','app','.') :
    for name in ('gradlew','settings.gradle','settings.gradle.kts','build.gradle','build.gradle.kts'):
        if exists(sub, name): candidates.append(os.path.join(p, sub))
# flutter/reactnative/capacitor/cordova
for sub in ('android', 'android/app', 'platforms/android'):
    if os.path.isdir(os.path.join(p, sub)):
        candidates.append(os.path.join(p, sub))
# deep search (limited)
for pat in ('**/gradlew','**/settings.gradle','**/settings.gradle.kts','**/build.gradle','**/build.gradle.kts','**/AndroidManifest.xml'):
    for hit in glob.glob(os.path.join(p, pat), recursive=True):
        d = os.path.dirname(hit)
        # avoid node_modules/build outputs
        if any(x in d.split(os.sep) for x in ('node_modules','.git','build','ios')):
            continue
        candidates.append(d)
# pick best: prefer one containing gradlew + settings.gradle
def score(d):
    s=0
    if os.path.exists(os.path.join(d,'gradlew')): s+=10
    if os.path.exists(os.path.join(d,'settings.gradle')) or os.path.exists(os.path.join(d,'settings.gradle.kts')): s+=8
    if os.path.exists(os.path.join(d,'build.gradle')) or os.path.exists(os.path.join(d,'build.gradle.kts')): s+=5
    if os.path.exists(os.path.join(d,'app','build.gradle')) or os.path.exists(os.path.join(d,'app','build.gradle.kts')): s+=4
    if os.path.basename(d)=='android': s+=2
    # penalize deep
    s -= (d.replace(p,'').count(os.sep))*0.2
    return -s
uniq=[]
seen=set()
for c in candidates:
    c=os.path.abspath(c)
    if c not in seen:
        seen.add(c); uniq.append(c)
uniq.sort(key=score)
android_root = uniq[0] if uniq else None

# project type hints
is_flutter = exists('pubspec.yaml') and (exists('android') or exists('lib'))
is_rn = exists('package.json') and (exists('android') or exists('app.json'))
is_cap = exists('capacitor.config.ts') or exists('capacitor.config.json') or exists('capacitor.config.js')
is_cordova = exists('config.xml') and (exists('www') or exists('platforms'))

pkg_json = read(os.path.join(p,'package.json'))
if is_flutter:
    info['type']='flutter'
elif is_rn and ('react-native' in pkg_json or exists('android')):
    info['type']='react-native'
elif is_cap:
    info['type']='capacitor'
elif is_cordova:
    info['type']='cordova'
elif android_root:
    info['type']='native-android'

if android_root:
    info['android_root']=android_root
    info['has_gradlew']=os.path.exists(os.path.join(android_root,'gradlew'))
    # wrapper
    for wp in [os.path.join(android_root,'gradle','wrapper','gradle-wrapper.properties'), os.path.join(p,'gradle','wrapper','gradle-wrapper.properties')]:
        if os.path.exists(wp):
            info['gradle_wrapper']=wp
            w=read(wp)
            m=re.search(r'distributionUrl=.*gradle-([0-9.]+)-',w)
            if m: info['gradle_version']=m.group(1)
            break
    # settings/modules
    settings = read(os.path.join(android_root,'settings.gradle')) + '\n' + read(os.path.join(android_root,'settings.gradle.kts'))
    mods = re.findall(r"include\s*\(?['\"]:([^'\"]+)['\"]", settings)
    if not mods:
        mods = re.findall(r"['\"]:([^'\"]+)['\"]", settings)
    if mods:
        info['module'] = mods[0]
    elif os.path.isdir(os.path.join(android_root,'app')):
        info['module']='app'
    # root build
    root_build = read(os.path.join(android_root,'build.gradle')) + '\n' + read(os.path.join(android_root,'build.gradle.kts'))
    m=re.search(r"com\.android\.tools\.build:gradle:([0-9.]+)", root_build)
    if m: info['agp_version']=m.group(1)
    m=re.search(r"agpVersion\s*=\s*['\"]([0-9.]+)['\"]", root_build)
    if m and not info['agp_version']: info['agp_version']=m.group(1)
    m=re.search(r"kotlin_version\s*=\s*['\"]([0-9.]+)['\"]", root_build)
    if m: info['kotlin_version']=m.group(1)
    m=re.search(r"org\.jetbrains\.kotlin:kotlin-gradle-plugin:([0-9.]+)", root_build)
    if m and not info['kotlin_version']: info['kotlin_version']=m.group(1)

    # module build
    mod = info['module'] or 'app'
    app_build = read(os.path.join(android_root,mod,'build.gradle')) + '\n' + read(os.path.join(android_root,mod,'build.gradle.kts'))
    if not app_build.strip():
        # try to find any module build
        for hit in glob.glob(os.path.join(android_root,'*','build.gradle*')):
            app_build += '\n'+read(hit)
    def grab(patterns):
        for pat in patterns:
            m=re.search(pat, app_build)
            if m: return m.group(1)
        return None
    info['compile_sdk']=grab([r'compileSdkVersion\s+(\d+)', r'compileSdk\s*=?\s*(\d+)'])
    info['compile_sdk_minor']=grab([r'compileSdkMinor\s*=?\s*(\d+)'])
    info['target_sdk']=grab([r'targetSdkVersion\s+(\d+)', r'targetSdk\s*=?\s*(\d+)'])
    info['min_sdk']=grab([r'minSdkVersion\s+(\d+)', r'minSdk\s*=?\s*(\d+)'])
    info['build_tools']=grab([r'buildToolsVersion\s*[\"\']([^\"\']+)[\"\']'])
    info['ndk_version']=grab([r'ndkVersion\s*[\"\']([^\"\']+)[\"\']'])
    info['application_id']=grab([r'applicationId\s*[\"\']([^\"\']+)[\"\']', r'namespace\s*[\"\']([^\"\']+)[\"\']'])

    # manifest
    for mp in [os.path.join(android_root,mod,'src','main','AndroidManifest.xml'), os.path.join(android_root,'src','main','AndroidManifest.xml')]:
        if os.path.exists(mp):
            info['manifest']=mp
            man=read(mp)
            if not info['application_id']:
                m=re.search(r'package\s*=\s*"([^"]+)"', man)
                if m: info['application_id']=m.group(1)
            break
    # build system
    if os.path.exists(os.path.join(android_root,'build.gradle.kts')) or os.path.exists(os.path.join(android_root,mod,'build.gradle.kts')):
        info['build_system']='gradle-kotlin-dsl'
    elif os.path.exists(os.path.join(android_root,'build.gradle')) or os.path.exists(os.path.join(android_root,mod,'build.gradle')):
        info['build_system']='gradle-groovy'

# java required heuristic (based on AGP/Gradle)
def ver_tuple(v):
    try: return tuple(int(x) for x in v.split('.')[:3])
    except: return (0,)
agp = ver_tuple(info.get('agp_version') or '')
gradle = ver_tuple(info.get('gradle_version') or '')
java='17'
if agp >= (8,0,0) or gradle >= (8,0,0):
    java='17'
elif agp >= (7,0,0) or gradle >= (7,0,0):
    java='11'
elif agp >= (4,2,0) or gradle >= (6,7,0):
    java='11' # 11 ok, 8 also often ok
elif agp > (0,0,0) or gradle > (0,0,0):
    java='8'
else:
    # fallback: inspect wrapper/gradle properties
    java='8'
# special case: AGP 7.x needs 11; AGP 4.x works with 8; AGP 3.x needs 8
if agp >= (7,0,0) and agp < (8,0,0):
    java='11'
if agp > (0,0,0) and agp < (4,2,0):
    java='8'
if agp >= (8,0,0):
    java='17'
# React Native / Expo / Capacitor / Cordova always need JDK 17+ (AGP 8+),
# even when android/ is generated later (Expo prebuild) and no AGP is found yet.
if info['type'] in ('react-native','capacitor','cordova') and java == '8':
    java = '17'
info['java_required']=java

# build command hint
if info['type'] == 'flutter':
    info['build_command']='flutter build apk --debug'
elif info['type'] == 'react-native':
    info['build_command']='cd android && ./gradlew assembleDebug'
elif info['type'] in ('capacitor','cordova','native-android'):
    info['build_command']='./gradlew assembleDebug'
else:
    info['build_command']=None

print(json.dumps(info, ensure_ascii=False))
PY
