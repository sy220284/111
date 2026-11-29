#!/usr/bin/env bash
set -euo pipefail

OUT_ROOT="${1:?usage: prepare-termux-python.sh <generated-output-dir>}"
RUNTIME_ABIS="${DSH_RUNTIME_ABIS:-arm64-v8a}"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CACHE_DIR="${TERMUX_RUNTIME_CACHE:-$ROOT_DIR/.gradle/runtime-cache/termux-python}"
TERMUX_REPO="${TERMUX_REPO:-https://packages-cf.termux.dev/apt/termux-main}"
TERMUX_REPO_FALLBACK="${TERMUX_REPO_FALLBACK:-https://packages.termux.dev/apt/termux-main}"
TERMUX_REPOS=("$TERMUX_REPO")
if [ "$TERMUX_REPO_FALLBACK" != "$TERMUX_REPO" ]; then
  TERMUX_REPOS+=("$TERMUX_REPO_FALLBACK")
fi
TERMUX_KEY_COMMIT="93c8e0b136bf39e2eb1735f9187f43d7e029bb2e"
TERMUX_KEY_FINGERPRINT="CC72CF8BA7DBFA0182877D045A897D96E57CF20C"
PYTHON_PACKAGE="python"
PYTHON_PACKAGE_VERSION="3.14.10"
PYTHON_RUNTIME_VERSION="$PYTHON_PACKAGE_VERSION"
PYTHON_PIP_PACKAGE_VERSION=""
PYTHON_MAJOR_MINOR="3.14"
TERMUX_PREFIX="/data/data/com.termux/files/usr"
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
mkdir -p "$OUT_ROOT/jniLibs" "$OUT_ROOT/assets/runtime/python/notices" "$CACHE_DIR"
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

resolve_runtime_packages() {
  local packages_file="$1"
  shift
  python3 - "$packages_file" "$@" <<'PY'
import re, sys
path = sys.argv[1]
roots = sys.argv[2:]
stanzas = {}
with open(path, encoding="utf-8", errors="strict") as fh:
    current = {}
    continuation = None
    for raw in list(fh) + ["\n"]:
        line = raw.rstrip("\n")
        if not line:
            name = current.get("Package")
            if name:
                stanzas[name] = current
            current = {}
            continuation = None
            continue
        if line[:1].isspace() and continuation:
            current[continuation] = current.get(continuation, "") + " " + line.strip()
            continue
        key, sep, value = line.partition(": ")
        if sep:
            current[key] = value
            continuation = key

providers = {}
for name, stanza in stanzas.items():
    for provided in stanza.get("Provides", "").split(","):
        candidate = provided.strip().split()[0] if provided.strip() else ""
        if candidate:
            providers.setdefault(candidate, []).append(name)

def normalize(alt):
    alt = re.sub(r"\([^)]*\)", "", alt).strip()
    alt = alt.split()[0] if alt else ""
    if ":" in alt:
        alt = alt.split(":", 1)[0]
    return alt

if not roots:
    raise SystemExit("runtime package roots are empty")

queue = list(roots)
seen = set()
ordered = []
while queue:
    name = queue.pop(0)
    if name in seen:
        continue
    stanza = stanzas.get(name)
    if stanza is None:
        raise SystemExit(f"dependency package not found: {name}")
    seen.add(name)
    ordered.append(name)
    dependency_text = ",".join(
        value for key in ("Pre-Depends", "Depends")
        if (value := stanza.get(key))
    )
    for group in dependency_text.split(","):
        alternatives = [normalize(x) for x in group.split("|")]
        selected = None
        for candidate in alternatives:
            if candidate in stanzas:
                selected = candidate
                break
            if candidate in providers:
                selected = sorted(providers[candidate])[0]
                break
        if selected and selected not in seen:
            queue.append(selected)

for name in ordered:
    print(name)
PY
}

patch_python_runtime() {
  local stdlib="$1"
  local subprocess_file="$stdlib/subprocess.py"
  local posixpath_file="$stdlib/posixpath.py"
  python3 - "$subprocess_file" "$posixpath_file" "$TERMUX_PREFIX" <<'PY'
import pathlib, sys
subprocess_path = pathlib.Path(sys.argv[1])
posixpath_path = pathlib.Path(sys.argv[2])
prefix = sys.argv[3]
subprocess_text = subprocess_path.read_text(encoding="utf-8")
needle = prefix + "/bin/sh"
if needle not in subprocess_text:
    raise SystemExit("Termux Python subprocess 默认 shell 路径未找到")
subprocess_path.write_text(
    subprocess_text.replace(needle, "/system/bin/sh"),
    encoding="utf-8",
)
if posixpath_path.is_file():
    text = posixpath_path.read_text(encoding="utf-8")
    text = text.replace(prefix + "/bin", "/system/bin")
    posixpath_path.write_text(text, encoding="utf-8")
print("patched Python subprocess shell and default path")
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

verify_dependency_closure() {
  local executable="$1"
  local lib_dir="$2"
  local stdlib_dir="$3"
  local missing=0

  while IFS= read -r -d '' elf; do
    if ! head -c 4 "$elf" | grep -q $'\x7fELF'; then
      continue
    fi
    verify_elf_alignment "$elf"
    while IFS= read -r needed; do
      [ -z "$needed" ] && continue
      if is_system_library "$needed"; then
        continue
      fi
      if [ ! -f "$lib_dir/$needed" ]; then
        echo "Python ELF 缺少运行库：$needed（来源：$elf）" >&2
        missing=1
      fi
    done < <(readelf -dW "$elf" 2>/dev/null | sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p')
  done < <(
    printf '%s\0' "$executable"
    find "$lib_dir" -maxdepth 1 -type f -print0
    find "$stdlib_dir" -type f -name '*.so' -print0
  )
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
  local selected_index="$index_dir/Packages.selected-python"
  python3 "$ROOT_DIR/tools/runtime/termux_package_lock.py" select python "$apt_arch" "$packages_file" "$selected_index"
  packages_file="$selected_index"

  local actual_python_version
  actual_python_version="$(package_field "$packages_file" "$PYTHON_PACKAGE" Version)"
  if [ "$actual_python_version" != "$PYTHON_PACKAGE_VERSION" ]; then
    echo "Python 版本漂移：期望 $PYTHON_PACKAGE_VERSION，实际 $actual_python_version" >&2
    exit 1
  fi

  # libandroid-support is a real Termux runtime library (not an Android system lib).
  # Keep it as an explicit root because Python/readline ELF objects require
  # libandroid-support.so and repository metadata can vary across architectures.
  mapfile -t runtime_packages < <(
    resolve_runtime_packages "$packages_file" "$PYTHON_PACKAGE" "python-pip" "libandroid-support"
  )
  [ "${#runtime_packages[@]}" -gt 0 ] || {
    echo "Python 运行时依赖解析为空：$apt_arch" >&2
    exit 1
  }

  python3 "$ROOT_DIR/tools/runtime/termux_package_lock.py" python "$apt_arch" "$packages_file" "${runtime_packages[@]}"

  local jni_dir="$OUT_ROOT/jniLibs/$android_abi"
  local asset_root="$OUT_ROOT/assets/runtime/python/$android_abi"
  local lib_dir="$asset_root/lib"
  local home_dir="$asset_root/home"
  local stdlib_dir="$home_dir/lib/python$PYTHON_MAJOR_MINOR"
  local manifest="$asset_root/packages.tsv"
  mkdir -p "$jni_dir" "$lib_dir" "$home_dir/lib"
  : > "$manifest"

  for pkg in "${runtime_packages[@]}"; do
    local version filename digest
    version="$(package_field "$packages_file" "$pkg" Version)"
    filename="$(package_field "$packages_file" "$pkg" Filename)"
    digest="$(package_field "$packages_file" "$pkg" SHA256)"
    [ -n "$version" ] && [ -n "$filename" ] && [ -n "$digest" ] || {
      echo "Termux 包索引字段缺失：$pkg ($apt_arch)" >&2
      exit 1
    }

    local deb="$CACHE_DIR/debs/$apt_arch/$(basename "$filename")"
    fetch_repo_path "$filename" "$deb" "$digest"

    local extracted="$WORK_DIR/$apt_arch/$pkg"
    rm -rf "$extracted"
    mkdir -p "$extracted"
    dpkg-deb -x "$deb" "$extracted"
    local prefix="$extracted$TERMUX_PREFIX"

    if [ "$pkg" = "python-pip" ]; then
      if [ -n "$PYTHON_PIP_PACKAGE_VERSION" ] && [ "$PYTHON_PIP_PACKAGE_VERSION" != "$version" ]; then
        echo "Python pip 双架构包版本不一致：$PYTHON_PIP_PACKAGE_VERSION / $version" >&2
        exit 1
      fi
      PYTHON_PIP_PACKAGE_VERSION="$version"
    fi

    if [ "$pkg" = "$PYTHON_PACKAGE" ]; then
      local python_bin="$prefix/bin/python$PYTHON_MAJOR_MINOR"
      [ -f "$python_bin" ] || {
        echo "Termux Python 缺少 bin/python$PYTHON_MAJOR_MINOR" >&2
        exit 1
      }
      [ -d "$prefix/lib/python$PYTHON_MAJOR_MINOR" ] || {
        echo "Termux Python 缺少标准库 python$PYTHON_MAJOR_MINOR" >&2
        exit 1
      }
      cp -L "$python_bin" "$jni_dir/libdsh_python.so"
      chmod 0755 "$jni_dir/libdsh_python.so"
      cp -aL "$prefix/lib/python$PYTHON_MAJOR_MINOR" "$home_dir/lib/"

      # Termux may place the unversioned libpython link under the Python config
      # directory instead of directly under prefix/lib (notably on x86_64).
      # Extension modules DT_NEEDED that exact basename, while LD_LIBRARY_PATH
      # only contains our flat runtime lib directory, so collect every packaged
      # libpython variant there before dependency-closure verification.
      while IFS= read -r -d '' python_library; do
        local python_library_name
        python_library_name="$(basename "$python_library")"
        cp -L "$python_library" "$lib_dir/$python_library_name"
        chmod 0644 "$lib_dir/$python_library_name"
      done < <(
        find "$prefix/lib" \( -type f -o -type l \) \
          -name "libpython$PYTHON_MAJOR_MINOR.so*" -print0
      )

      patch_python_runtime "$stdlib_dir"
      # 解释器内部自测扩展与正常 Python 脚本执行无关，禁止装入 APK。
      if [ -d "$stdlib_dir/lib-dynload" ]; then
        find "$stdlib_dir/lib-dynload" -maxdepth 1 -type f -name '_test*.so' -delete
      fi
      # Patched stdlib source must be authoritative. Precompiled bytecode from the
      # Termux package can otherwise keep compiled-in Termux paths even after the
      # .py source has been rewritten for this app.
      find "$stdlib_dir" -type d -name "__pycache__" -prune -exec rm -rf {} +
      find "$stdlib_dir" -type f -name '*.pyc' -delete
    fi

    # Python wheels and Termux's python-pip package live in site-packages.
    # Preserve their pure-Python modules in the relocated interpreter home.
    if [ -d "$prefix/lib/python$PYTHON_MAJOR_MINOR/site-packages" ]; then
      local site_dir="$home_dir/lib/python$PYTHON_MAJOR_MINOR/site-packages"
      mkdir -p "$site_dir"
      cp -a "$prefix/lib/python$PYTHON_MAJOR_MINOR/site-packages/." "$site_dir/"
    fi

    if [ -d "$prefix/lib" ]; then
      while IFS= read -r -d '' library; do
        local name
        name="$(basename "$library")"
        cp -L "$library" "$lib_dir/$name"
        chmod 0644 "$lib_dir/$name"
      done < <(find "$prefix/lib" -maxdepth 1 \( -type f -o -type l \) -name 'lib*.so*' -print0)
    fi

    if [ -f "$prefix/etc/tls/cert.pem" ]; then
      mkdir -p "$home_dir/etc/tls"
      cp "$prefix/etc/tls/cert.pem" "$home_dir/etc/tls/cert.pem"
      chmod 0644 "$home_dir/etc/tls/cert.pem"
    fi
    if [ -f "$prefix/etc/tls/openssl.cnf" ]; then
      mkdir -p "$home_dir/etc/tls"
      cp "$prefix/etc/tls/openssl.cnf" "$home_dir/etc/tls/openssl.cnf"
      chmod 0644 "$home_dir/etc/tls/openssl.cnf"
    fi

    if [ -f "$prefix/share/doc/$pkg/copyright" ]; then
      cp "$prefix/share/doc/$pkg/copyright" "$OUT_ROOT/assets/runtime/python/notices/$pkg.txt"
    fi
    printf '%s\t%s\t%s\t%s\n' "$pkg" "$version" "$filename" "$digest" >> "$manifest"
  done

  # Termux pip points its vendored certifi bundle at the Termux prefix.
  # Replace the absolute symlink with the actual signed CA bundle from this APK.
  local pip_cert="$stdlib_dir/site-packages/pip/_vendor/certifi/cacert.pem"
  if [ -L "$pip_cert" ]; then
    [ -s "$home_dir/etc/tls/cert.pem" ] || {
      echo "pip CA bundle 尚未准备：$android_abi" >&2
      exit 1
    }
    rm "$pip_cert"
    cp "$home_dir/etc/tls/cert.pem" "$pip_cert"
  fi
  if find "$stdlib_dir/site-packages" -type l -print -quit | grep -q .; then
    echo "Python 包仍存在无法在 APK 中使用的符号链接：$android_abi" >&2
    exit 1
  fi

  [ -f "$jni_dir/libdsh_python.so" ] || {
    echo "Python 可执行文件未生成：$android_abi" >&2
    exit 1
  }
  [ -f "$stdlib_dir/site-packages/pip/__main__.py" ] || {
    echo "Python pip 模块未生成：$android_abi" >&2
    exit 1
  }
  [ -f "$stdlib_dir/os.py" ] || {
    echo "Python 标准库未生成：$android_abi" >&2
    exit 1
  }
  [ -s "$home_dir/etc/tls/cert.pem" ] || {
    echo "Python CA 证书未生成：$android_abi" >&2
    exit 1
  }
  [ -s "$home_dir/etc/tls/openssl.cnf" ] || {
    echo "Python OpenSSL 配置未生成：$android_abi" >&2
    exit 1
  }
  if find "$stdlib_dir" -type f -name '*.pyc' -print -quit | grep -q .; then
    echo "Python 标准库仍残留预编译字节码：$android_abi" >&2
    exit 1
  fi

  verify_dependency_closure "$jni_dir/libdsh_python.so" "$lib_dir" "$stdlib_dir"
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

[ -n "$PYTHON_PIP_PACKAGE_VERSION" ] || { echo "pip 版本未知" >&2; exit 1; }
printf '%s\n' "$PYTHON_PIP_PACKAGE_VERSION" > "$OUT_ROOT/assets/runtime/python/pip-version.txt"
printf '%s\n' "$PYTHON_RUNTIME_VERSION" > "$OUT_ROOT/assets/runtime/python/python-version.txt"
echo "Python runtime prepared: $PYTHON_RUNTIME_VERSION"
