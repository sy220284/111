#!/usr/bin/env bash
set -euo pipefail

OUT_ROOT="${1:?usage: prepare-termux-node.sh <generated-output-dir>}"
RUNTIME_ABIS="${DSH_RUNTIME_ABIS:-arm64-v8a}"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CACHE_DIR="${TERMUX_RUNTIME_CACHE:-$ROOT_DIR/.runtime-cache/termux-node}"
TERMUX_REPO="${TERMUX_REPO:-https://packages-cf.termux.dev/apt/termux-main}"
TERMUX_REPO_FALLBACK="${TERMUX_REPO_FALLBACK:-https://packages.termux.dev/apt/termux-main}"
TERMUX_REPOS=("$TERMUX_REPO")
if [ "$TERMUX_REPO_FALLBACK" != "$TERMUX_REPO" ]; then
  TERMUX_REPOS+=("$TERMUX_REPO_FALLBACK")
fi
TERMUX_KEY_COMMIT="93c8e0b136bf39e2eb1735f9187f43d7e029bb2e"
TERMUX_KEY_FINGERPRINT="CC72CF8BA7DBFA0182877D045A897D96E57CF20C"
NODE_PACKAGE="nodejs"
# Use the exact signed Termux package index while keeping the verified Node major 26.
# All requested Android ABIs must use one matching package version.
NODE_PACKAGE_VERSION=""
NODE_RUNTIME_VERSION=""
RUNTIME_PACKAGES=(nodejs libc++ openssl c-ares libicu libsqlite zlib libffi)
SYSTEM_LIBS=(
  libc.so libdl.so libm.so liblog.so libandroid.so libpthread.so librt.so
)

source "$ROOT_DIR/tools/runtime/runtime-download.sh"

for tool in curl gpgv python3 dpkg-deb readelf sha256sum; do
  command -v "$tool" >/dev/null 2>&1 || {
    echo "缺少构建工具：$tool" >&2
    exit 1
  }
done

rm -rf "$OUT_ROOT"
mkdir -p "$OUT_ROOT/jniLibs" "$OUT_ROOT/assets/runtime/node/notices" "$CACHE_DIR"
WORK_DIR="$(mktemp -d)"
GNUPGHOME="$WORK_DIR/gnupg"
mkdir -m 700 "$GNUPGHOME"
trap 'rm -rf "$WORK_DIR"' EXIT

KEY_FILE="$CACHE_DIR/termux-autobuilds.gpg"
if [ ! -s "$KEY_FILE" ]; then
  runtime_download -fL --retry 3 --connect-timeout 15 \
    "https://raw.githubusercontent.com/termux/termux-packages/$TERMUX_KEY_COMMIT/packages/termux-keyring/termux-autobuilds.gpg" \
    -o "$KEY_FILE"
fi

source "$ROOT_DIR/tools/runtime/verify-termux-signature.sh"

fetch_repo_path() {
  local relative="$1"
  local dest="$2"
  local expected_sha256="$3"
  mkdir -p "$(dirname "$dest")"

  if [ -s "$dest" ] &&
    printf '%s  %s\n' "$expected_sha256" "$dest" | sha256sum -c - >/dev/null 2>&1; then
    return 0
  fi
  rm -f "$dest"

  local tmp="${dest}.part"
  local repo
  for repo in "${TERMUX_REPOS[@]}"; do
    rm -f "$tmp"
    if runtime_download -fL --retry 2 --retry-all-errors --retry-delay 2 --connect-timeout 20         "$repo/$relative" -o "$tmp" &&
      printf '%s  %s\n' "$expected_sha256" "$tmp" | sha256sum -c - >/dev/null 2>&1; then
      mv "$tmp" "$dest"
      return 0
    fi
    echo "Termux 包镜像不可用或 SHA256 不匹配，切换备用源：$repo" >&2
  done
  rm -f "$tmp"
  echo "所有 Termux 镜像均无法提供已校验包：$relative" >&2
  return 1
}

package_field() {
  local packages_file="$1"
  local package_name="$2"
  local field="$3"
  python3 - "$packages_file" "$package_name" "$field" <<'PY'
import sys
path, wanted, field = sys.argv[1:4]
with open(path, encoding="utf-8", errors="strict") as fh:
    stanza = {}
    for raw in fh:
        line = raw.rstrip("\n")
        if not line:
            if stanza.get("Package") == wanted:
                print(stanza.get(field, ""))
                raise SystemExit(0)
            stanza = {}
            continue
        if line[:1].isspace():
            continue
        key, sep, value = line.partition(": ")
        if sep:
            stanza[key] = value
    if stanza.get("Package") == wanted:
        print(stanza.get(field, ""))
        raise SystemExit(0)
raise SystemExit(f"package not found: {wanted}")
PY
}

verify_packages_index() {
  local inrelease="$1"
  local packages="$2"
  local apt_arch="$3"

  verify_termux_signature "$inrelease" "$KEY_FILE" "$TERMUX_KEY_FINGERPRINT" "$GNUPGHOME" || {
    echo "Termux InRelease 签名验证失败：$apt_arch" >&2
    exit 1
  }

  grep -Fxq "Origin: termux-main stable" "$inrelease" || {
    echo "Termux InRelease Origin 不匹配：$apt_arch" >&2
    exit 1
  }

  local entry="main/binary-$apt_arch/Packages"
  local expected
  expected="$(python3 - "$inrelease" "$entry" <<'PY'
import sys
path, wanted = sys.argv[1:3]
inside = False
for raw in open(path, encoding="utf-8", errors="strict"):
    line = raw.rstrip("\n")
    if line == "SHA256:":
        inside = True
        continue
    if inside:
        if line and not line.startswith(" "):
            break
        parts = line.split()
        if len(parts) == 3 and parts[2] == wanted:
            print(parts[0])
            raise SystemExit(0)
raise SystemExit(f"SHA256 entry not found: {wanted}")
PY
)"
  printf '%s  %s\n' "$expected" "$packages" | sha256sum -c - >/dev/null
}

fetch_verified_repo_index() {
  local packages_file="$1"
  local inrelease_file="$2"
  local apt_arch="$3"

  if [ -s "$packages_file" ] && [ -s "$inrelease_file" ] &&
    (verify_packages_index "$inrelease_file" "$packages_file" "$apt_arch"); then
    return 0
  fi

  rm -f "$packages_file" "$inrelease_file"
  local packages_tmp="${packages_file}.part"
  local inrelease_tmp="${inrelease_file}.part"
  local repo
  for repo in "${TERMUX_REPOS[@]}"; do
    rm -f "$packages_tmp" "$inrelease_tmp"
    if runtime_download -fL --retry 2 --retry-all-errors --retry-delay 2 --connect-timeout 20         "$repo/dists/stable/main/binary-$apt_arch/Packages" -o "$packages_tmp" &&
      runtime_download -fL --retry 2 --retry-all-errors --retry-delay 2 --connect-timeout 20         "$repo/dists/stable/InRelease" -o "$inrelease_tmp" &&
      (verify_packages_index "$inrelease_tmp" "$packages_tmp" "$apt_arch"); then
      mv "$packages_tmp" "$packages_file"
      mv "$inrelease_tmp" "$inrelease_file"
      return 0
    fi
    echo "Termux 索引镜像不可用或校验失败，切换备用源：$repo" >&2
  done

  rm -f "$packages_tmp" "$inrelease_tmp"
  echo "所有 Termux 镜像的索引均不可用：$apt_arch" >&2
  return 1
}

patch_node_shell() {
  local node="$1"
  python3 - "$node" <<'PY'
import pathlib, sys
path = pathlib.Path(sys.argv[1])
data = path.read_bytes()
needle = b"/data/data/com.termux/files/usr/bin/sh"
replacement = b"/system/bin/sh"
count = data.count(needle)
if count < 1:
    raise SystemExit("Termux Node 默认 shell 字符串未找到，拒绝生成不可预测运行时")
padded = replacement + b"\0" * (len(needle) - len(replacement))
path.write_bytes(data.replace(needle, padded))
print(f"patched default shell occurrences: {count}")
PY
}

verify_elf_alignment() {
  local file="$1"
  while IFS= read -r alignment; do
    case "$alignment" in
      0x4000|0x8000|0x10000|0x20000|0x40000|0x80000|0x100000) ;;
      *)
        echo "ELF 未满足 16KB 页面对齐：$file ($alignment)" >&2
        exit 1
        ;;
    esac
  done < <(readelf -lW "$file" | awk '$1 == "LOAD" { print $NF }')
}

is_system_library() {
  local wanted="$1"
  local system_library
  for system_library in "${SYSTEM_LIBS[@]}"; do
    [ "$system_library" = "$wanted" ] && return 0
  done
  return 1
}

verify_dependencies() {
  local node="$1"
  local lib_dir="$2"
  local missing=0
  while IFS= read -r needed; do
    [ -z "$needed" ] && continue
    if is_system_library "$needed"; then
      continue
    fi
    if [ ! -f "$lib_dir/$needed" ]; then
      echo "Node 缺少运行库：$needed" >&2
      missing=1
    fi
  done < <(readelf -dW "$node" | sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p')
  [ "$missing" -eq 0 ]
}

prepare_arch() {
  local apt_arch="$1"
  local android_abi="$2"
  local index_dir="$CACHE_DIR/index-$apt_arch"
  local packages_file="$index_dir/Packages"
  local inrelease_file="$index_dir/InRelease"

  if [ "${DSH_RUNTIME_OFFLINE:-false}" != true ]; then
    rm -rf "$index_dir"
  fi
  mkdir -p "$index_dir"
  fetch_verified_repo_index "$packages_file" "$inrelease_file" "$apt_arch"
  local selected_index="$index_dir/Packages.selected-node"
  python3 "$ROOT_DIR/tools/runtime/termux_package_lock.py" select node "$apt_arch" "$packages_file" "$selected_index"
  packages_file="$selected_index"

  python3 "$ROOT_DIR/tools/runtime/termux_package_lock.py" node "$apt_arch" "$packages_file" "${RUNTIME_PACKAGES[@]}"

  local jni_dir="$OUT_ROOT/jniLibs/$android_abi"
  local lib_dir="$OUT_ROOT/assets/runtime/node/$android_abi/lib"
  local manifest="$OUT_ROOT/assets/runtime/node/$android_abi/packages.tsv"
  mkdir -p "$jni_dir" "$lib_dir"
  : > "$manifest"

  for pkg in "${RUNTIME_PACKAGES[@]}"; do
    local version filename digest
    version="$(package_field "$packages_file" "$pkg" Version)"
    filename="$(package_field "$packages_file" "$pkg" Filename)"
    digest="$(package_field "$packages_file" "$pkg" SHA256)"
    [ -n "$version" ] && [ -n "$filename" ] && [ -n "$digest" ] || {
      echo "Termux 包索引字段缺失：$pkg ($apt_arch)" >&2
      exit 1
    }
    if [ "$pkg" = "$NODE_PACKAGE" ]; then
      local runtime_version="${version%%-*}"
      if ! [[ "$runtime_version" =~ ^26\.[0-9]+\.[0-9]+$ ]]; then
        echo "Node 主版本不符合 26.x 兼容范围：$version" >&2
        exit 1
      fi
      if [ -n "$NODE_PACKAGE_VERSION" ] && [ "$version" != "$NODE_PACKAGE_VERSION" ]; then
        echo "Node 双架构包版本不一致：$NODE_PACKAGE_VERSION / $version" >&2
        exit 1
      fi
      NODE_PACKAGE_VERSION="$version"
      NODE_RUNTIME_VERSION="$runtime_version"
    fi

    local deb="$CACHE_DIR/debs/$apt_arch/$(basename "$filename")"
    fetch_repo_path "$filename" "$deb" "$digest"

    local extracted="$WORK_DIR/$apt_arch/$pkg"
    rm -rf "$extracted"
    mkdir -p "$extracted"
    dpkg-deb -x "$deb" "$extracted"

    local prefix="$extracted/data/data/com.termux/files/usr"
    if [ "$pkg" = "$NODE_PACKAGE" ]; then
      [ -f "$prefix/bin/node" ] || {
        echo "Termux $pkg 缺少 bin/node" >&2
        exit 1
      }
      cp "$prefix/bin/node" "$jni_dir/libdsh_node.so"
      chmod 0755 "$jni_dir/libdsh_node.so"
      patch_node_shell "$jni_dir/libdsh_node.so"
    else
      if [ -d "$prefix/lib" ]; then
        while IFS= read -r -d '' library; do
          local name
          name="$(basename "$library")"
          cp -L "$library" "$lib_dir/$name"
          chmod 0644 "$lib_dir/$name"
        done < <(find "$prefix/lib" -maxdepth 1 \( -type f -o -type l \) -name 'lib*.so*' -print0)
      fi
    fi

    if [ -f "$prefix/share/doc/$pkg/copyright" ]; then
      cp "$prefix/share/doc/$pkg/copyright" "$OUT_ROOT/assets/runtime/node/notices/$pkg.txt"
    fi
    printf '%s\t%s\t%s\t%s\n' "$pkg" "$version" "$filename" "$digest" >> "$manifest"
  done

  verify_elf_alignment "$jni_dir/libdsh_node.so"
  while IFS= read -r -d '' library; do
    if head -c 4 "$library" | grep -q $'\x7fELF'; then
      verify_elf_alignment "$library"
    fi
  done < <(find "$lib_dir" -maxdepth 1 -type f -print0)
  verify_dependencies "$jni_dir/libdsh_node.so" "$lib_dir"
}

IFS=',' read -r -a requested_abis <<< "$RUNTIME_ABIS"
for android_abi in "${requested_abis[@]}"; do
  case "$android_abi" in
    arm64-v8a) prepare_arch aarch64 arm64-v8a ;;
    x86_64) prepare_arch x86_64 x86_64 ;;
    *)
      echo "不支持的运行时 ABI：$android_abi" >&2
      exit 1
      ;;
  esac
done

# npm is JavaScript, not an Android-native executable. Bundle the verified CLI source
# and let the app's already-shipped Node executable interpret it from app-private data.
NPM_VERSION="$(python3 "$ROOT_DIR/tools/runtime/npm_archive.py" version)"
NPM_SHA512="$(python3 "$ROOT_DIR/tools/runtime/npm_archive.py" sha512)"
npm_archive="$CACHE_DIR/npm-$NPM_VERSION.tgz"
if ! printf '%s  %s\n' "$NPM_SHA512" "$npm_archive" | sha512sum -c - >/dev/null 2>&1; then
  if [ "${DSH_RUNTIME_OFFLINE:-false}" = true ]; then
    echo "缺少已校验的 npm 离线归档：$npm_archive" >&2
    exit 1
  fi
  rm -f "$npm_archive"
  runtime_download -fL --retry 3 --connect-timeout 15 \
    "https://registry.npmjs.org/npm/-/npm-$NPM_VERSION.tgz" -o "$npm_archive"
fi
printf '%s  %s\n' "$NPM_SHA512" "$npm_archive" | sha512sum -c - >/dev/null || exit 1
python3 - "$npm_archive" "$OUT_ROOT/assets/runtime/node/npm" "$NPM_VERSION" <<'PY'
import json
import pathlib
import shutil
import sys
import tarfile

archive, raw_target, version = sys.argv[1:]
target = pathlib.Path(raw_target)
target.mkdir(parents=True, exist_ok=True)
total = 0
with tarfile.open(archive, mode="r:gz") as contents:
    for member in contents:
        parts = pathlib.PurePosixPath(member.name).parts
        if not parts or parts[0] != "package" or "." in parts or ".." in parts:
            raise SystemExit(f"npm archive has invalid path: {member.name}")
        if not (member.isdir() or member.isfile()):
            raise SystemExit(f"npm archive contains non-regular entry: {member.name}")
        destination = target.joinpath(*parts)
        if member.isdir():
            destination.mkdir(parents=True, exist_ok=True)
            continue
        total += member.size
        if total > 90 * 1024 * 1024:
            raise SystemExit("npm archive exceeds maximum unpacked size")
        destination.parent.mkdir(parents=True, exist_ok=True)
        with contents.extractfile(member) as source, destination.open("wb") as output:
            shutil.copyfileobj(source, output)
cli = target / "package/bin/npm-cli.js"
manifest = target / "package/package.json"
if not cli.is_file() or json.loads(manifest.read_text(encoding="utf-8"))["version"] != version:
    raise SystemExit("npm CLI manifest or version verification failed")
PY
printf '%s\n' "$NPM_VERSION" > "$OUT_ROOT/assets/runtime/node/npm-version.txt"

printf '%s\n' "$NODE_RUNTIME_VERSION" > "$OUT_ROOT/assets/runtime/node/node-version.txt"
echo "Node runtime prepared: $NODE_RUNTIME_VERSION"
