#!/usr/bin/env bash
# @author kongweiguang
#
# 在 macOS（本地或通过 macssh 远程连接）编译 nndesk-mobile-core 的 iOS 真机与双架构模拟器静态库，
# 使用 lipo 合并模拟器切片（arm64 + x86_64），并携带 UniFFI/C 媒体桥接头文件与 module.modulemap
# 打包产出 ios/Frameworks/NnDeskMobileCoreFFI.xcframework，供 xtool / SwiftPM 零 unsafeFlags 构建。

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IOS_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
MOBILE_ROOT="$(cd "${IOS_DIR}/.." && pwd)"
RUST_DIR="${MOBILE_ROOT}/rust"
FFI_INCLUDE_DIR="${IOS_DIR}/Sources/NnDeskMobileCoreFFI/include"
FRAMEWORKS_DIR="${IOS_DIR}/Frameworks"
XCFRAMEWORK_OUT="${FRAMEWORKS_DIR}/NnDeskMobileCoreFFI.xcframework"

PROFILE="${NNDESK_CARGO_PROFILE:-release}"
REFRESH_BINDINGS=0

# 解析命令行参数，支持切换 debug/release 构建配置以及按需重新生成 Swift UniFFI 绑定。
parse_args() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --debug)
        PROFILE="debug"
        shift
        ;;
      --release)
        PROFILE="release"
        shift
        ;;
      --refresh-bindings)
        REFRESH_BINDINGS=1
        shift
        ;;
      -h|--help)
        cat <<'EOF'
用法: ./ios/scripts/build_xcframework_macos.sh [--release|--debug] [--refresh-bindings]

选项:
  --release           以 release 模式编译 iOS 静态库（默认）
  --debug             以 debug 模式编译 iOS 静态库（加快开发期迭代）
  --refresh-bindings  先编译 macOS 宿主动态库并刷新 Sources/NnDeskMobileCore* 绑定
EOF
        exit 0
        ;;
      *)
        echo "[build_xcframework_macos] 未知参数: $1" >&2
        exit 2
        ;;
    esac
  done
}

# 校验 macOS 构建环境、Xcode 命令行工具与 Rust iOS 交叉编译目标。
# 统一固定 IPHONEOS_DEPLOYMENT_TARGET=17.0 以对齐 Package.swift 的 .iOS(.v17)，避免 C 依赖链接版本告警。
ensure_macos_env() {
  if [[ "$(uname -s)" != "Darwin" ]]; then
    echo "[build_xcframework_macos] 错误: 本脚本必须在 macOS (Darwin) 环境下运行。" >&2
    exit 1
  fi

  export PATH="$HOME/.cargo/bin:/opt/homebrew/bin:/usr/local/bin:$PATH"
  export IPHONEOS_DEPLOYMENT_TARGET="${IPHONEOS_DEPLOYMENT_TARGET:-17.0}"

  for tool in cargo rustup xcrun xcodebuild; do
    if ! command -v "${tool}" >/dev/null 2>&1; then
      echo "[build_xcframework_macos] 缺少必需工具: ${tool}" >&2
      exit 1
    fi
  done

  local active_tc
  active_tc="$(cd "${RUST_DIR}" && rustup show active-toolchain | awk '{print $1}')"
  echo "[build_xcframework_macos] 使用 Rust 工具链: ${active_tc} (IPHONEOS_DEPLOYMENT_TARGET=${IPHONEOS_DEPLOYMENT_TARGET})"

  rustup target add --toolchain "${active_tc}" \
    aarch64-apple-ios \
    aarch64-apple-ios-sim \
    x86_64-apple-ios
}

# 可选步骤：在 macOS 宿主编译 dylib 并调用工作区内 nndesk-uniffi-bindgen 刷新 Swift 绑定与头文件。
# 默认关闭以避免无意覆盖仓库已锁定的生成文件；仅在传入 --refresh-bindings 或头文件缺失时执行。
refresh_swift_bindings_if_needed() {
  if [[ "${REFRESH_BINDINGS}" -ne 1 && -f "${FFI_INCLUDE_DIR}/nndesk_mobile_coreFFI.h" ]]; then
    return 0
  fi

  echo "[build_xcframework_macos] 编译宿主库以生成最新 Swift UniFFI 绑定..."
  cargo build --locked --manifest-path "${RUST_DIR}/Cargo.toml" -p nndesk-mobile-core --lib

  local host_dylib="${CARGO_TARGET_DIR:-${RUST_DIR}/target}/debug/libnndesk_mobile_core.dylib"
  local gen_tmp
  gen_tmp="$(mktemp -d)"
  trap 'rm -rf "${gen_tmp}"' RETURN

  cargo run --locked --manifest-path "${RUST_DIR}/Cargo.toml" -p nndesk-uniffi-bindgen -- \
    generate --library "${host_dylib}" --language swift --out-dir "${gen_tmp}"

  mkdir -p "${IOS_DIR}/Sources/NnDeskMobileCore" "${FFI_INCLUDE_DIR}"
  local gen_swift="${gen_tmp}/nndesk_mobile_core.swift"
  if [[ ! -f "${gen_swift}" && -f "${gen_tmp}/NnDeskMobileCore.swift" ]]; then
    gen_swift="${gen_tmp}/NnDeskMobileCore.swift"
  fi
  local gen_header="${gen_tmp}/nndesk_mobile_coreFFI.h"
  if [[ ! -f "${gen_header}" && -f "${gen_tmp}/NnDeskMobileCoreFFI.h" ]]; then
    gen_header="${gen_tmp}/NnDeskMobileCoreFFI.h"
  fi
  cp -f "${gen_swift}" "${IOS_DIR}/Sources/NnDeskMobileCore/nndesk_mobile_core.swift"
  cp -f "${gen_header}" "${FFI_INCLUDE_DIR}/nndesk_mobile_coreFFI.h"
}

# 编译真机 arm64 与模拟器 arm64 + x86_64 三路静态库，并用 lipo 合并模拟器通用切片。
build_ios_staticlibs() {
  local cargo_flags=(--locked --manifest-path "${RUST_DIR}/Cargo.toml" -p nndesk-mobile-core --lib)
  local lib_subdir="debug"
  if [[ "${PROFILE}" == "release" ]]; then
    cargo_flags+=(--release)
    lib_subdir="release"
  fi

  local targets=(
    aarch64-apple-ios
    aarch64-apple-ios-sim
    x86_64-apple-ios
  )
  for target in "${targets[@]}"; do
    echo "[build_xcframework_macos] 正在编译 ${target} (${PROFILE})..."
    cargo build "${cargo_flags[@]}" --target "${target}"
  done

  local target_root="${CARGO_TARGET_DIR:-${RUST_DIR}/target}"
  DEVICE_LIB="${target_root}/aarch64-apple-ios/${lib_subdir}/libnndesk_mobile_core.a"
  local sim_arm64="${target_root}/aarch64-apple-ios-sim/${lib_subdir}/libnndesk_mobile_core.a"
  local sim_x86_64="${target_root}/x86_64-apple-ios/${lib_subdir}/libnndesk_mobile_core.a"

  mkdir -p "${STAGE_DIR}/sim-universal"
  SIM_UNIVERSAL_LIB="${STAGE_DIR}/sim-universal/libnndesk_mobile_core.a"

  echo "[build_xcframework_macos] 使用 lipo 合并模拟器静态库切片 (arm64 + x86_64)..."
  xcrun lipo -create "${sim_arm64}" "${sim_x86_64}" -output "${SIM_UNIVERSAL_LIB}"
  xcrun lipo -info "${DEVICE_LIB}"
  xcrun lipo -info "${SIM_UNIVERSAL_LIB}"
}

# 组装 XCFramework 头文件与模块映射。
# 静态库 XCFramework 在 SwiftPM / xtool 下统一通过 HeadersPath (-I <slice>/Headers) 解析
# 单一 Headers/module.modulemap，不额外写入 <slice>/Modules/module.modulemap 以杜绝 Clang 模块重定义。
assemble_xcframework() {
  if [[ ! -f "${FFI_INCLUDE_DIR}/nndesk_mobile_coreFFI.h" ]]; then
    echo "[build_xcframework_macos] 错误: 缺少 ${FFI_INCLUDE_DIR}/nndesk_mobile_coreFFI.h" >&2
    exit 1
  fi

  local header_stage="${STAGE_DIR}/Headers"
  mkdir -p "${header_stage}"
  cp -f "${FFI_INCLUDE_DIR}"/*.h "${header_stage}/"

  if [[ -f "${FFI_INCLUDE_DIR}/module.modulemap" ]]; then
    cp -f "${FFI_INCLUDE_DIR}/module.modulemap" "${header_stage}/module.modulemap"
  else
    cat >"${header_stage}/module.modulemap" <<'EOF'
module NnDeskMobileCoreFFI {
    header "nndesk_mobile_coreFFI.h"
    header "c_media_bridge.h"
    export *
}
EOF
  fi

  mkdir -p "${FRAMEWORKS_DIR}"
  rm -rf "${XCFRAMEWORK_OUT}"

  echo "[build_xcframework_macos] 生成 ${XCFRAMEWORK_OUT}..."
  xcodebuild -create-xcframework \
    -library "${DEVICE_LIB}" -headers "${header_stage}" \
    -library "${SIM_UNIVERSAL_LIB}" -headers "${header_stage}" \
    -output "${XCFRAMEWORK_OUT}"

  echo "[build_xcframework_macos] 完成: ${XCFRAMEWORK_OUT}"
}

main() {
  parse_args "$@"
  ensure_macos_env

  STAGE_DIR="$(mktemp -d)"
  trap 'rm -rf "${STAGE_DIR}"' EXIT

  refresh_swift_bindings_if_needed
  build_ios_staticlibs
  assemble_xcframework
}

main "$@"
