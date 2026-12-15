#!/usr/bin/env bash
#
# 重编 libcctvdecrypt.so 为 16 KB 页对齐。
#
# 背景：本 so 由官方 H5E wasm 经 wasm2c 转成 C 后预编译入库，早前的预编译
# 产物按 4 KB 页对齐（PT_LOAD p_align=4096），在 Android 15+ 设备会触发
# 「应用不符合 16 KB 对齐要求 / ELF 段对齐检查失败」系统提示。系统检查的
# 是 ELF 内部 PT_LOAD 段的 p_align，zipalign -P 16384 无法修复——必须重编。
#
# 源码齐全（app/src/main/cpp/），构建不依赖工程 Gradle/NDK 配置，只需一份
# NDK r27+ 的 clang（用 lld 链接，支持 -z max-page-size=16384）。
#
# 用法：
#   ./scripts/rebuild-cctvdecrypt-16k.sh <NDK_HOME> [项目根目录]
#   NDK_HOME=... ./scripts/rebuild-cctvdecrypt-16k.sh
#
# 说明：
#   - 必须用能保留符号链接的方式解压 NDK（unzip / tar / bsdtar）。若只能用
#     JDK 的 `jar xf`，解压后须手动重建 bin/ 里被存成普通文本的符号链接
#     （如 clang -> clang-18、ld.lld -> lld 共约 14 个），否则链接器找不到。
#   - /tmp 若为小 tmpfs（本机 256M 已满），编译大 C 文件会报
#     "IO failure on output stream: No space left on device"，把 TMPDIR 指到
#     空间充足的目录即可（本脚本默认用项目下的 .tmp/clang-tmp）。
#
set -euo pipefail

NDK_HOME="${1:-${NDK_HOME:-}}"
PROJECT_DIR="${2:-$(cd "$(dirname "$0")/.." && pwd)}"

if [[ -z "$NDK_HOME" || ! -d "$NDK_HOME" ]]; then
  echo "用法: $0 <NDK_HOME> [项目根目录]" >&2
  echo "NDK_HOME 需为含 toolchains/llvm/prebuilt/<host>/bin 的 NDK 根目录" >&2
  exit 1
fi

# 解析 host 三元组对应的 clang wrapper（Linux 为 linux-x86_64，macOS 为 darwin-x86_64 等）
HOST_DIR=""
for d in "$NDK_HOME"/toolchains/llvm/prebuilt/*/bin; do
  [[ -d "$d" ]] && HOST_DIR="$d" && break
done
if [[ -z "$HOST_DIR" ]]; then
  echo "未在 $NDK_HOME 找到 toolchains/llvm/prebuilt/*/bin" >&2
  exit 1
fi

CC="$HOST_DIR/aarch64-linux-android28-clang"
if [[ ! -x "$CC" ]]; then
  echo "缺少可执行 clang: $CC" >&2
  echo "若用 jar 解压导致符号链接丢失，请先重建 bin/ 下的符号链接。" >&2
  exit 1
fi

SRC="$PROJECT_DIR/app/src/main/cpp"
DST="$PROJECT_DIR/app/src/main/jniLibs/arm64-v8a/libcctvdecrypt.so"
WORK_TMP="${TMPDIR:-$PROJECT_DIR/.tmp/clang-tmp}"
mkdir -p "$WORK_TMP"
OUT="$(mktemp "$WORK_TMP/libcctvdecrypt-16k.XXXXXX.so")"
export TMPDIR="$WORK_TMP"

# 16 KB 页对齐：lld 的 -z max-page-size 与 common-page-size 必须同时设 16384，
# 这样每个 PT_LOAD 段 p_align 才是 16384（Android 16 KB 检查只看 ELF p_align）。
ALIGN_FLAGS="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"

echo "NDK clang: $($CC --version 2>/dev/null | head -1)"
echo "源码目录: $SRC"
echo "编译 libcctvdecrypt.so（16 KB 对齐）..."
"$CC" -O2 -fPIC -shared \
  -I"$SRC" -I"$SRC/generated" -I"$SRC/wasm-rt" \
  $ALIGN_FLAGS \
  -llog -lm \
  "$SRC/cctv_decryptor.c" \
  "$SRC/generated/cctv_h5e_wasm.c" \
  "$SRC/wasm-rt/wasm-rt-impl.c" \
  "$SRC/wasm-rt/wasm-rt-mem-impl.c" \
  -o "$OUT"

# 校验 ELF PT_LOAD 段对齐（读 ELF header 的 e_phoff/e_phentsize/e_phnum）
verify_align() {
  "$HOST_DIR/llvm-readelf" -l "$1" 2>/dev/null \
    | awk '/LOAD/{for(i=1;i<=NF;i++) if($i=="0x4000") found=1} END{exit !found}'
}
if ! verify_align "$OUT"; then
  echo "编译产物的 PT_LOAD 段未达 16 KB 对齐，中止替换。" >&2
  "$HOST_DIR/llvm-readelf" -l "$OUT" 2>/dev/null | grep -E 'LOAD|Align' >&2 || true
  exit 1
fi
echo "对齐校验通过：PT_LOAD p_align=0x4000 (16384)"

# JNI 导出符号自检（3 个入口必须齐全）
SYMS="$("$HOST_DIR/llvm-readelf" -Ws "$OUT" 2>/dev/null \
  | grep -oE 'Java_com_livetv_android_media_CctvNativeDecryptor_[A-Za-z]+' | sort -u)"
for need in decryptTransportStream cancelPendingDecrypts releaseThreadContext; do
  grep -q "$need" <<<"$SYMS" || { echo "缺少 JNI 符号 $need，中止替换。" >&2; exit 1; }
done
echo "JNI 符号自检通过：3 个入口齐全"

# 备份原 so 并替换
BAK="${DST}.4k-original.bak"
if [[ -f "$DST" && ! -f "$BAK" ]]; then
  cp "$DST" "$BAK"
  echo "原 so 已备份: $BAK"
fi
cp "$OUT" "$DST"
echo "已替换入库 so: $DST"
echo "完成。重新执行 assembleDebug 打包，并用真机验证不再出现 16 KB 对齐提示。"
