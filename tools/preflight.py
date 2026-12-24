#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
android-yolo-aim 构建前静态自检（不需要 JDK / Gradle / Android SDK）。

它做的事，等价于编译器最容易报错的那几类检查：
  1. 每个 .kt 的 package 与目录一致；顶层类/对象名不重复
  2. 跨文件引用 `Symbol.member` 的成员必须真实存在（AimConfig.xxx / BootInit.xxx / CaptureService.xxx ...）
  3. import 的工程内类必须能找到对应文件
  4. AndroidManifest 里声明的组件类必须存在；代码里用到的 Manifest.permission.* 必须已声明
  5. AimConfig 里引用的 assets 模型文件、jniLibs 里必须存在的 .so
  6. 括号/花括号配平、TODO/FIXME 残留、被删除的触摸方案标识符残留

用法：
    python3 tools/preflight.py            # 在工程根目录执行
退出码 0 = 全部通过；1 = 有 ERROR。
"""
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "app", "src", "main")
JAVA = os.path.join(SRC, "java")
ASSETS = os.path.join(SRC, "assets")
JNILIBS = os.path.join(SRC, "jniLibs", "arm64-v8a")
MANIFEST = os.path.join(SRC, "AndroidManifest.xml")

errors = []
warns = []


def err(msg):
    errors.append(msg)


def warn(msg):
    warns.append(msg)


def read(p):
    with open(p, encoding="utf-8") as f:
        return f.read()


def strip_code(s):
    """去掉注释与字符串字面量，避免误判括号与符号"""
    s = re.sub(r"/\*.*?\*/", "", s, flags=re.S)
    s = re.sub(r"//[^\n]*", "", s)
    s = re.sub(r'"""(?:.|\n)*?"""', '""', s)
    s = re.sub(r'"(?:\\.|[^"\\])*"', '""', s)
    s = re.sub(r"'(?:\\.|[^'\\])*'", "''", s)
    return s


# ---------- 1. 收集工程内符号 ----------
kt_files = []
for dp, _, fn in os.walk(JAVA):
    for f in fn:
        if f.endswith(".kt"):
            kt_files.append(os.path.join(dp, f))
kt_files.sort()

# symbol -> {"file":..., "members": set(), "kind": ...}
symbols = {}
file_symbols = {}

DECL_RE = re.compile(
    r"^\s*(?:@\w+(?:\([^)]*\))?\s*)*"
    r"(?:public\s+|internal\s+|private\s+|open\s+|abstract\s+|sealed\s+|data\s+|enum\s+|annotation\s+|companion\s+)*"
    r"(object|class|interface)\s+([A-Za-z_]\w*)",
    re.M,
)
MEMBER_RE = re.compile(
    r"^\s*(?:@\w+(?:\([^)]*\))?\s*)*"
    r"(?:public\s+|internal\s+|private\s+|protected\s+|override\s+|open\s+|abstract\s+|const\s+|lateinit\s+|inline\s+|suspend\s+|external\s+|operator\s+|infix\s+|@\w+\s+)*"
    r"(?:val|var|fun)\s+(?:<[^>]+>\s+)?([A-Za-z_]\w*)",
    re.M,
)

for p in kt_files:
    raw = read(p)
    code = strip_code(raw)
    rel = os.path.relpath(p, ROOT)
    m = re.search(r"^\s*package\s+([\w.]+)", code, re.M)
    pkg = m.group(1) if m else ""
    expect_pkg = os.path.relpath(os.path.dirname(p), JAVA).replace(os.sep, ".")
    if pkg != expect_pkg:
        err(f"{rel}: package {pkg!r} 与目录 {expect_pkg!r} 不一致")
    names = []
    for dm in DECL_RE.finditer(code):
        kind, name = dm.group(1), dm.group(2)
        if name in symbols:
            err(f"{rel}: 顶层符号 {name} 与 {symbols[name]['file']} 重复")
        names.append(name)
        symbols[name] = {"file": rel, "kind": kind, "members": set()}
    # 成员：整文件扫描（够用，宁可多收不漏收）
    mem = set(m2.group(1) for m2 in MEMBER_RE.finditer(code))
    # 嵌套类型（如 BootProgressView.State 枚举）也算成员
    for nm2 in re.finditer(r"\b(?:enum\s+class|class|object|interface)\s+([A-Za-z_]\w*)", code):
        mem.add(nm2.group(1))
    # 枚举项（State.IDLE 这类全大写常量）
    for nm3 in re.finditer(r"\b([A-Z][A-Z0-9_]{2,})\b", code):
        mem.add(nm3.group(1))
    for n in names:
        symbols[n]["members"] = mem
    file_symbols[rel] = {"pkg": pkg, "names": names}

# ---------- 2. 跨文件成员引用 ----------
REF_RE = re.compile(r"\b([A-Z][A-Za-z0-9_]*)\.([A-Za-z_]\w*)")
# 这些是标准库/Android 类型，不检查
STD_PREFIX = {
    "System", "String", "Integer", "Float", "Double", "Long", "Boolean", "Math", "Thread",
    "ProcessBuilder", "Runtime", "File", "RandomAccessFile", "FileChannel", "ByteBuffer",
    "ByteOrder", "Charsets", "Log", "Build", "Settings", "Uri", "Intent", "Bundle", "Handler",
    "Looper", "SystemClock", "Bitmap", "Canvas", "Paint", "RectF", "PointF", "Color",
    "ColorStateList", "Typeface", "Gravity", "View", "TextView", "LinearLayout", "ScrollView",
    "SeekBar", "Switch", "EditText", "Toast", "WindowManager", "DisplayMetrics", "ImageReader",
    "PixelFormat", "Image", "MediaProjection", "MediaProjectionManager", "VirtualDisplay",
    "DisplayManager", "Notification", "NotificationChannel", "NotificationManager", "Service",
    "Activity", "Manifest", "Build", "ValueAnimator", "DecelerateInterpolator", "RadialGradient",
    "LinearGradient", "Shader", "GradientDrawable", "DashPathEffect", "MotionEvent", "Locale",
    "ArrayList", "BooleanArray", "IntArray", "FloatArray", "ByteArray", "Pair", "Unit",
    "R", "JniCallBack",  # JniCallBack 单独检查
}
for p in kt_files:
    raw = read(p)
    code = strip_code(raw)
    rel = os.path.relpath(p, ROOT)
    for m in REF_RE.finditer(code):
        sym, member = m.group(1), m.group(2)
        if sym in STD_PREFIX or sym not in symbols:
            continue
        if member not in symbols[sym]["members"]:
            err(f"{rel}: {sym}.{member} 在 {symbols[sym]['file']} 中不存在")

# ---------- 3. import 检查 ----------
for p in kt_files:
    raw = read(p)
    rel = os.path.relpath(p, ROOT)
    for m in re.finditer(r"^\s*import\s+([\w.]+)", raw, re.M):
        fq = m.group(1)
        if fq.startswith(("android.", "androidx.", "java.", "kotlin.", "kotlinx.")):
            continue
        cls = fq.split(".")[-1]
        if cls not in symbols:
            err(f"{rel}: import {fq} 找不到对应类")

# ---------- 4. Manifest ----------
man = read(MANIFEST)
for m in re.finditer(r'android:name="\.([A-Za-z_]\w*)"', man):
    if m.group(1) not in symbols:
        err(f"AndroidManifest.xml: 组件 .{m.group(1)} 没有对应类")
declared_perms = set(re.findall(r'android:name="(android\.permission\.[A-Z_]+)"', man))
used_perms = set()
for p in kt_files:
    used_perms |= set(re.findall(r"Manifest\.permission\.([A-Z_]+)", read(p)))
for perm in sorted(used_perms):
    if f"android.permission.{perm}" not in declared_perms:
        err(f"代码用到 Manifest.permission.{perm}，但 AndroidManifest.xml 未声明")
# 触摸注入权限不应再出现
for bad in ("VIRTUAL_INPUT_DEVICE", "INJECT_EVENTS"):
    if bad in man:
        err(f"AndroidManifest.xml 仍声明触摸注入权限 {bad}（陀螺仪专版不需要）")

# ---------- 5. assets / jniLibs ----------
cfg = read(os.path.join(JAVA, "com", "dafeiyu", "AimConfig.kt"))
for m in re.finditer(r'const val (MODEL_\w+)\s*=\s*"([^"]+)"', cfg):
    name, fn = m.group(1), m.group(2)
    if not os.path.exists(os.path.join(ASSETS, fn)):
        err(f"AimConfig.{name} 指向的 assets/{fn} 不存在")
for so in ("libaimbot.so", "libroot_daemon.so", "libgyro_shim.so"):
    if not os.path.exists(os.path.join(JNILIBS, so)):
        err(f"jniLibs/arm64-v8a/{so} 缺失")
# libaimbot.so 由 JniCallBack 用 System.loadLibrary("aimbot") 加载；
# daemon / shim 由 RootBridge + GyroController 按文件名拼路径加载
jni = read(os.path.join(JAVA, "com", "yolotouchhelp", "aimbot", "inference", "JniCallBack.kt"))
if 'loadLibrary("aimbot")' not in jni:
    err("JniCallBack.kt 缺少 System.loadLibrary(\"aimbot\")")
root_gyro = read(os.path.join(JAVA, "com", "dafeiyu", "RootBridge.kt")) + read(
    os.path.join(JAVA, "com", "dafeiyu", "GyroController.kt"))
for so in ("libroot_daemon.so", "libgyro_shim.so"):
    if so not in root_gyro:
        err(f"{so} 未在 RootBridge/GyroController 中被引用")
if "package com.yolotouchhelp.aimbot.inference" not in jni:
    err("JniCallBack.kt package 异常")

# ---------- 6. 结构/残留 ----------
for p in kt_files:
    raw = read(p)
    code = strip_code(raw)
    rel = os.path.relpath(p, ROOT)
    for a, b, nm in (("{", "}", "花括号"), ("(", ")", "圆括号")):
        if code.count(a) != code.count(b):
            err(f"{rel}: {nm}不配平 {code.count(a)} vs {code.count(b)}")
    if "runOnUiThread" in code and not rel.endswith("MainActivity.kt"):
        err(f"{rel}: Service/非 Activity 中调用了 runOnUiThread（应为 Handler(Looper.getMainLooper()).post）")
    if "TODO" in raw or "FIXME" in raw:
        warn(f"{rel}: 残留 TODO/FIXME")
    for bad in ("TriggerController", "AutoTuner", "BezierMover", "AreaSettingsView",
                "AimConfig.areas", "modeName", "tuneStatus", "triggerStats"):
        if bad in code:
            err(f"{rel}: 残留已删除的触摸方案标识符 {bad}")

# ---------- 6b. 方法实参数量 & 字符串模板变量 ----------
def split_args(argstr):
    """按顶层逗号切分实参（跳过括号内）"""
    args, depth, cur, in_str = [], 0, [], False
    for ch in argstr:
        if ch == '"':
            in_str = not in_str
        if not in_str:
            if ch in '([{':
                depth += 1
            elif ch in ')]}':
                depth -= 1
            elif ch == ',' and depth == 0:
                args.append(''.join(cur).strip())
                cur = []
                continue
        cur.append(ch)
    if ''.join(cur).strip():
        args.append(''.join(cur).strip())
    return args

for p in kt_files:
    raw = read(p)
    code = strip_code(raw)
    rel = os.path.relpath(p, ROOT)
    for m in re.finditer(r"\.(createVirtualDisplay)\s*\(", code):
        i = m.end()
        depth, j = 1, i
        while j < len(code) and depth > 0:
            if code[j] == '(': depth += 1
            elif code[j] == ')': depth -= 1
            j += 1
        n = len(split_args(code[i:j-1]))
        if n != 8:
            err(f"{rel}: {m.group(1)} 传了 {n} 个实参；MediaProjection 的重载需要 8 个（name,w,h,dpi,flags,surface,callback,handler）")
    # $var 模板变量：必须在同文件声明，或是工程内符号成员
    local_names = set(re.findall(r"\b(?:val|var)\s+([A-Za-z_]\w*)", code))
    # 函数/构造器参数与 lambda 参数（含 it）
    local_names |= set(re.findall(r"\b([A-Za-z_]\w*)\s*:\s*[A-Za-z_<>(),?\s.?]+?\s*(?:[,)])", code))
    local_names |= set(re.findall(r"\{\s*([A-Za-z_]\w*)\s*(?:->|,)", code))
    local_names |= {"it", "this", "packageName"}
    all_members = set().union(*(v["members"] for v in symbols.values()))
    for m in re.finditer(r'\"([^"\\]*\$[A-Za-z_][^"\\]*)\"', raw):
        for v in re.findall(r"\$([A-Za-z_]\w*)", m.group(1)):
            if v not in local_names and v not in all_members and v not in symbols:
                err(f"{rel}: 字符串模板引用了未定义的变量 ${v}")

# ---------- 6c. companion object 内不得引用实例字段 ----------
for p in kt_files:
    raw = read(p)
    code = strip_code(raw)
    rel = os.path.relpath(p, ROOT)
    cm = re.search(r"companion\s+object\s*(?:[\w:]+\s*)?\{", code)
    if not cm:
        continue
    depth, j = 1, cm.end()
    while j < len(code) and depth > 0:
        if code[j] == '{': depth += 1
        elif code[j] == '}': depth -= 1
        j += 1
    cbody = code[cm.end():j-1]
    companion_names = set(re.findall(r"\b(?:val|var|fun)\s+([A-Za-z_]\w*)", cbody))
    # 实例字段：类体里、companion 之外声明的 val/var
    inst_names = set(re.findall(r"\b(?:val|var)\s+([A-Za-z_]\w*)", code[:cm.start()] + code[j:]))
    for m in re.finditer(r"\b([A-Za-z_]\w*)\b", cbody):
        n = m.group(1)
        if n in inst_names and n not in companion_names:
            err(f"{rel}: companion object 引用了实例字段 {n}（应为 companion 级静态引用）")

# ---------- 7. gradle 关键项 ----------
gb = read(os.path.join(ROOT, "app", "build.gradle"))
for key in ("namespace 'com.dafeiyu'", 'applicationId "com.dafeiyu"', "compileSdk 34",
            "minSdk 26", "targetSdk 34", "noCompress 'tflite'"):
    if key not in gb:
        err(f"app/build.gradle 缺少关键配置：{key}")

# ---------- 输出 ----------
print(f"扫描 {len(kt_files)} 个 .kt，{len(symbols)} 个顶层符号")
for w in warns:
    print("WARN  " + w)
for e in errors:
    print("ERROR " + e)
if errors:
    print(f"\n✗ {len(errors)} 个 ERROR，{len(warns)} 个 WARN")
    sys.exit(1)
print(f"\n✓ 静态自检通过（{len(warns)} 个 WARN）")
