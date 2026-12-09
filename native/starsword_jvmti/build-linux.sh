#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# build-linux.sh — 在 Linux/macOS 上构建 starsword_jvmti 原生 agent
#
# 用法：
#   ./build-linux.sh                     # 自动找 JDK：$JDK_HOME > $JAVA_HOME > PATH 上的 javac
#   JDK_HOME=/opt/jdk-17 ./build-linux.sh
#   bash build-linux.sh                  # 若从 Windows 迁过来没有可执行位，直接用 bash 跑
#
# 产物：build/libstarsword_jvmti.so（Linux）/ build/libstarsword_jvmti.dylib（macOS）
#       Windows 请用 build-win.ps1（MSVC/CMake）。
#
# 说明：
#   - 本仓库交付机是 Windows 且没有 C 工具链，这个脚本只能在有 gcc/clang 的机器上验证；
#   - 不引入任何第三方库，只用 JDK 头文件 + libc；
#   - 通过 -agentpath 加载时用绝对路径即可；若用 Attach API 的 loadAgentLibrary("starsword_jvmti")，
#     库名需要是 libstarsword_jvmti.so，并让 build 目录在 LD_LIBRARY_PATH 上。
# ---------------------------------------------------------------------------
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

log()  { printf '[build-linux] %s\n' "$*"; }
fail() { printf '[build-linux] ERROR: %s\n' "$*" >&2; exit 1; }

# ---- 1) 定位 JDK 17 --------------------------------------------------------
JDK="${JDK_HOME:-${JAVA_HOME:-}}"
if [ -z "$JDK" ]; then
    if command -v javac >/dev/null 2>&1; then
        JAVAC_BIN="$(command -v javac)"
        # <jdk>/bin/javac -> <jdk>
        JDK="$(cd "$(dirname "$JAVAC_BIN")/.." && pwd)"
    fi
fi
[ -n "$JDK" ] || fail "找不到 JDK 17。请设置 JDK_HOME 或 JAVA_HOME（需包含 include/jvmti.h）。"
[ -f "$JDK/include/jvmti.h" ] || fail "$JDK/include/jvmti.h 不存在，请确认指向 JDK 17 安装目录（不是 JRE）。"
log "JDK_HOME = $JDK"

# ---- 2) 选择平台头目录 ----------------------------------------------------
UNAME_S="$(uname -s 2>/dev/null || echo Linux)"
case "$UNAME_S" in
    Linux*)  PLATFORM_INC="linux";  LIB_EXT="so";    LIB_PREFIX="lib";;
    Darwin*) PLATFORM_INC="darwin"; LIB_EXT="dylib"; LIB_PREFIX="lib";;
    *)       fail "不支持的平台：$UNAME_S（本脚本仅覆盖 Linux/macOS；Windows 用 build-win.ps1）";;
esac
[ -d "$JDK/include/$PLATFORM_INC" ] || fail "缺少 $JDK/include/$PLATFORM_INC（JDK 头文件不完整？）"

# ---- 3) 编译器与输出 ------------------------------------------------------
CC_BIN="${CC:-}"
if [ -z "$CC_BIN" ]; then
    if command -v gcc >/dev/null 2>&1; then CC_BIN="gcc";
    elif command -v clang >/dev/null 2>&1; then CC_BIN="clang";
    else fail "找不到 C 编译器（gcc/clang）。请安装 build-essential 或 Xcode Command Line Tools。"; fi
fi

OUT_DIR="$SCRIPT_DIR/build"
mkdir -p "$OUT_DIR"
OUT_LIB="$OUT_DIR/${LIB_PREFIX}starsword_jvmti.$LIB_EXT"

SOURCES=( "$SCRIPT_DIR"/src/*.c )
[ -e "${SOURCES[0]}" ] || fail "src/*.c 为空"

log "编译器：$CC_BIN ($($CC_BIN --version 2>/dev/null | head -n 1))"
log "源文件：${#SOURCES[@]} 个 -> $OUT_LIB"

# 编译选项：
#   -std=c11           严格 C11（代码内不用编译器扩展）
#   -D_GNU_SOURCE      Linux 下 clock_gettime/syscall 等声明需要
#   -fPIC -shared      生成可被 JVM dlopen 的共享库
#   -fvisibility=default 必须保留：Agent_OnLoad/Agent_OnAttach/JNI_OnLoad 要能 dlsym 到
CFLAGS=(
    -std=c11 -O2 -g0
    -Wall -Wextra -Wno-unused-parameter
    -fPIC -fvisibility=default
    -D_GNU_SOURCE
    -I"$JDK/include" -I"$JDK/include/$PLATFORM_INC" -I"$SCRIPT_DIR/src"
)

EXTRA_LDFLAGS=()
if [ "$PLATFORM_INC" = "linux" ]; then
    LINK_MODE=( -shared )
    # Linux 现代 glibc 已并入 pthread；显式链接对老发行版更稳
    EXTRA_LDFLAGS+=( -pthread )
elif [ "$PLATFORM_INC" = "darwin" ]; then
    # macOS 用 -dynamiclib（-shared 在 clang/macOS 上语义不稳定），并避免安装名写成绝对路径
    LINK_MODE=( -dynamiclib )
    EXTRA_LDFLAGS+=( -install_name "@rpath/libstarsword_jvmti.dylib" )
else
    LINK_MODE=( -shared )
fi

"$CC_BIN" "${CFLAGS[@]}" "${LINK_MODE[@]}" "${SOURCES[@]}" -o "$OUT_LIB" "${EXTRA_LDFLAGS[@]}"

[ -f "$OUT_LIB" ] || fail "编译结束但未生成 $OUT_LIB"
log "构建成功：$OUT_LIB（$(wc -c < "$OUT_LIB") 字节）"

# ---- 4) 导出符号自检 ------------------------------------------------------
if command -v nm >/dev/null 2>&1; then
    if nm -D --defined-only "$OUT_LIB" 2>/dev/null | grep -Eq ' T (Agent_OnLoad|Agent_OnAttach|JNI_OnLoad)$' \
       || nm -gU "$OUT_LIB" 2>/dev/null | grep -Eq ' T _?(Agent_OnLoad|Agent_OnAttach|JNI_OnLoad)$'; then
        log "导出符号检查通过：Agent_OnLoad / Agent_OnAttach / JNI_OnLoad"
    else
        log "WARN: nm 未能确认导出符号（部分系统 nm 参数不同）。请手工执行："
        log "      nm -D $OUT_LIB | grep Agent_On"
    fi
fi

log "下一步：工具链/加载方式见 README.md；M0 验收需要有 JVM 的机器跑 attach。"
