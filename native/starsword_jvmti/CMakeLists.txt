# ---------------------------------------------------------------------------
# starsword_jvmti — JVMTI 原生 agent（M0 探针版）构建脚本
#
# 用法（推荐显式给 JDK 路径，避免机器上 ANDROID_HOME 之类的 JAVA_HOME 干扰）：
#   cmake -S . -B build -DSS_JDK_HOME="C:/Program Files/Microsoft/jdk-17.0.11.9-hotspot"
#   cmake --build build --config Release
#
# JDK 定位优先级：-DSS_JDK_HOME=... > 环境变量 JDK_HOME > 环境变量 JAVA_HOME。
# 头文件目录按平台自动挑选：include + include/win32 | include/linux | include/darwin。
# 输出：build/starsword_jvmti.dll（Windows）/ build/starsword_jvmti.so（Linux）/
#       build/starsword_jvmti.dylib（macOS）。
#
# 注意：本机（Windows，无 C 工具链）无法运行本脚本；它是在"有 MSVC/gcc 的机器"上用的。
# ---------------------------------------------------------------------------
cmake_minimum_required(VERSION 3.16)
project(starsword_jvmti C)

# 默认 Release，便于产物体积/性能稳定；仍可用 -DCMAKE_BUILD_TYPE=Debug 覆盖
if(NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
    set(CMAKE_BUILD_TYPE Release CACHE STRING "Build type" FORCE)
endif()

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
# 严格标准 C：源码不使用编译器扩展（Windows 走 MSVC 默认即可）
set(CMAKE_C_EXTENSIONS OFF)

# ---- JDK 17 头文件定位 ----------------------------------------------------
set(SS_JDK_HOME "" CACHE PATH "JDK 17 home（包含 include/jvmti.h）")
if(NOT SS_JDK_HOME)
    if(DEFINED ENV{JDK_HOME} AND NOT "$ENV{JDK_HOME}" STREQUAL "")
        set(SS_JDK_HOME "$ENV{JDK_HOME}")
    elseif(EXISTS "C:/Program Files/Microsoft/jdk-17.0.11.9-hotspot/include/jvmti.h")
        # 本仓库开发机的常见 JDK 17 路径（放在 JAVA_HOME 之前：本机 JAVA_HOME 可能指向别的 JDK）
        set(SS_JDK_HOME "C:/Program Files/Microsoft/jdk-17.0.11.9-hotspot")
    elseif(DEFINED ENV{JAVA_HOME} AND NOT "$ENV{JAVA_HOME}" STREQUAL "")
        set(SS_JDK_HOME "$ENV{JAVA_HOME}")
    endif()
endif()
if(NOT SS_JDK_HOME)
    message(FATAL_ERROR
        "找不到 JDK：请用 -DSS_JDK_HOME=<JDK17 路径> 指定，或设置环境变量 JDK_HOME / JAVA_HOME。")
endif()
if(NOT EXISTS "${SS_JDK_HOME}/include/jvmti.h")
    message(FATAL_ERROR
        "SS_JDK_HOME=${SS_JDK_HOME} 下没有 include/jvmti.h，请确认指向 JDK 17 安装目录（不是 JRE）。")
endif()
message(STATUS "starsword_jvmti: JDK_HOME = ${SS_JDK_HOME}")

# JDK 主版本提示：项目目标/验证环境是 JDK 17；拿到别的版本不致命，但应显式指定 JDK 17
if(EXISTS "${SS_JDK_HOME}/release")
    file(STRINGS "${SS_JDK_HOME}/release" SS_RELEASE_LINE REGEX "^JAVA_VERSION=")
    if(SS_RELEASE_LINE MATCHES "JAVA_VERSION=\"([0-9]+)")
        set(SS_JDK_MAJOR "${CMAKE_MATCH_1}")
        message(STATUS "starsword_jvmti: JDK major = ${SS_JDK_MAJOR}")
        if(NOT SS_JDK_MAJOR EQUAL 17)
            message(WARNING
                "目标运行环境是 JDK 17，当前 SS_JDK_HOME 是 JDK ${SS_JDK_MAJOR}；"
                "请用 -DSS_JDK_HOME=<JDK17 路径> 再构建（JVMTI 1.2 接口兼容，但按目标版本验证）。")
        endif()
    endif()
endif()

# ---- 源文件与目标 --------------------------------------------------------
file(GLOB SS_SOURCES CONFIGURE_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/src/*.c")
if(NOT SS_SOURCES)
    message(FATAL_ERROR "src/*.c 为空，无法构建。")
endif()
list(SORT SS_SOURCES)

# MinHook（vendored，只读依赖，不改其源码）：只用于构建 inline hook 的 trampoline。
# 为什么把源码编进同一个 DLL 而不是链接预编译 .lib：
#   1) 本机只有 MinGW，没有 MSVC 的 .lib；源码编进 DLL 在两条工具链上都成立；
#   2) 不会在运行期多出一个可被替换的 MinHook.dll（少一个加载点，少一个失败面）。
# 注意：MinHook 的源码目录在 selfcheck 的扫描根（native/starsword_jvmti）之外，
# 因此 A5 的"只用 C / 不 Freeze / 不 SuspendThread"文本断言不会把第三方代码算成我方代码；
# 我方对 MinHook 的调用面由 selfcheck §11.11 的 attachguard 断言单独管住。
set(SS_MINHOOK_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../minhook")
set(SS_MINHOOK_SOURCES
    "${SS_MINHOOK_ROOT}/src/hook.c"
    "${SS_MINHOOK_ROOT}/src/buffer.c"
    "${SS_MINHOOK_ROOT}/src/trampoline.c"
    "${SS_MINHOOK_ROOT}/src/hde/hde32.c"
    "${SS_MINHOOK_ROOT}/src/hde/hde64.c")
foreach(ss_mh_src ${SS_MINHOOK_SOURCES})
    if(NOT EXISTS "${ss_mh_src}")
        message(FATAL_ERROR
            "找不到 MinHook 源码 ${ss_mh_src}：native/minhook 必须随仓库提供（只读依赖，不许改源码）。")
    endif()
endforeach()

if(WIN32)
    add_library(starsword_jvmti SHARED ${SS_SOURCES} ${SS_MINHOOK_SOURCES})
else()
    # 非 Windows 不编 MinHook（它只有 Windows 实现）；attachguard 在那里编译成 no-op。
    add_library(starsword_jvmti SHARED ${SS_SOURCES})
endif()

# 头文件：JDK include 根 + 当前平台子目录（只添加存在的，跨平台只需一个 CMakeLists）
target_include_directories(starsword_jvmti PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/src")
if(WIN32)
    target_include_directories(starsword_jvmti PRIVATE "${SS_MINHOOK_ROOT}/include")
    # ss_hook.c 直接用 MinHook 的 HDE64 读目标函数前几条指令的长度（判断能否安全落 5 字节补丁）
    target_include_directories(starsword_jvmti PRIVATE "${SS_MINHOOK_ROOT}/src/hde")
endif()
foreach(ss_inc_dir "include" "include/win32" "include/linux" "include/darwin")
    if(EXISTS "${SS_JDK_HOME}/${ss_inc_dir}")
        target_include_directories(starsword_jvmti PRIVATE "${SS_JDK_HOME}/${ss_inc_dir}")
    endif()
endforeach()

# Windows：除 JNIEXPORT(__declspec(dllexport)) 外再开全符号导出双保险，
# 保证 Agent_OnLoad / Agent_OnAttach / JNI_OnLoad 一定可被 GetProcAddress 找到。
set_target_properties(starsword_jvmti PROPERTIES
    PREFIX ""
    OUTPUT_NAME "starsword_jvmti"
    WINDOWS_EXPORT_ALL_SYMBOLS ON
    C_VISIBILITY_PRESET default
    POSITION_INDEPENDENT_CODE ON
)

# 统一输出到 build 根目录（VS 多配置生成器默认会放到 build/Release，这里拉平，
# 与 docs/jvmti-native.md 里的 build/starsword_jvmti.dll 路径保持一致）
foreach(ss_cfg Release Debug RelWithDebInfo MinSizeRel)
    set_target_properties(starsword_jvmti PROPERTIES
        RUNTIME_OUTPUT_DIRECTORY_${ss_cfg} "${CMAKE_BINARY_DIR}"
        LIBRARY_OUTPUT_DIRECTORY_${ss_cfg} "${CMAKE_BINARY_DIR}"
        ARCHIVE_OUTPUT_DIRECTORY_${ss_cfg} "${CMAKE_BINARY_DIR}"
    )
endforeach()

# ---- 编译选项 ------------------------------------------------------------
if(MSVC)
    # /utf-8 必须：源码注释是 UTF-8 中文，否则 MSVC 会按 ANSI 代码页解析产生 C4819/乱码
    target_compile_options(starsword_jvmti PRIVATE /W4 /utf-8)
    target_compile_definitions(starsword_jvmti PRIVATE _CRT_SECURE_NO_WARNINGS)
else()
    target_compile_options(starsword_jvmti PRIVATE -Wall -Wextra -fPIC)
    if(APPLE)
        target_compile_definitions(starsword_jvmti PRIVATE _DARWIN_C_SOURCE)
    else()
        # Linux：clock_gettime/syscall 等需要 _GNU_SOURCE（-std=c11 会关掉 _DEFAULT_SOURCE）
        target_compile_definitions(starsword_jvmti PRIVATE _GNU_SOURCE)
    endif()
endif()

# ---- 平台附加链接 --------------------------------------------------------
if(NOT WIN32)
    # macOS 上 pthread_self 需要 pthread；Linux 现代 glibc 已并入 libc，但显式链接更稳
    find_package(Threads QUIET)
    if(Threads_FOUND)
        target_link_libraries(starsword_jvmti PRIVATE Threads::Threads)
    endif()
endif()

# ---- 构建后自检（可选）：确认导出符号存在 ---------------------------------
if(WIN32 AND MSVC)
    find_program(SS_DUMPBIN dumpbin.exe)
    if(SS_DUMPBIN)
        add_custom_command(TARGET starsword_jvmti POST_BUILD
            COMMAND ${SS_DUMPBIN} /nologo /exports "$<TARGET_FILE:starsword_jvmti>"
            COMMENT "starsword_jvmti: dumpbin /exports（应能看到 Agent_OnLoad / Agent_OnAttach / JNI_OnLoad）"
            VERBATIM)
    endif()
endif()
