#!/bin/bash
# Runtime Linux obrigatório para MCP STDIO e hooks executáveis: adiciona proot + Alpine + plugin Java ao APK.
# Em caso de erro, o build deve falhar claramente em vez de publicar um APK sem essas capacidades.
set -e
APP=android/app/src/main; PKG=$APP/java/com/codemobile/app; JNI=$APP/jniLibs/arm64-v8a
W=$(mktemp -d); mkdir -p "$JNI" "$APP/assets"

# 1) proot estático (loader separado) — builds prontos do green-green-avk/build-proot-android
git clone --depth 1 https://github.com/green-green-avk/build-proot-android "$W/bp"
echo "pacotes disponíveis:"; ls "$W/bp/packages" || true
T=$(find "$W/bp/packages" -maxdepth 1 -type f -iname '*aarch64*' -print | sort | head -1)
[ -n "$T" ] || { echo "sem pacote aarch64 de proot em $W/bp/packages"; exit 1; }
echo "Pacote PRoot: $(basename "$T")"
mkdir "$W/pr"; tar -xf "$T" -C "$W/pr"
PROOT=$(find "$W/pr" -type f -path '*bin/proot' | head -1); LOADER=$(find "$W/pr" -type f -path '*libexec/proot/loader' | head -1)
[ -n "$PROOT" ] && [ -n "$LOADER" ] || { echo "proot/loader não encontrados"; exit 1; }
cp "$PROOT" "$W/libproot.so"; cp "$LOADER" "$W/libproot-loader.so"

# 2) rootfs do Alpine (aarch64) embutido no APK (nome .bin para o Gradle não mexer no .gz)
B=https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64
# O CDN publica um índice HTML; o nome do tarball é lido desse índice.
INDEX=$(curl --retry 3 --retry-all-errors -fsSL "$B/")
F=$(printf '%s\n' "$INDEX" | grep -oE 'alpine-minirootfs-[0-9]+\.[0-9]+\.[0-9]+-aarch64\.tar\.gz' | sort -Vu | tail -n 1)
[ -n "$F" ] || { echo "rootfs do Alpine aarch64 não encontrado no índice $B/"; exit 1; }
echo "Alpine rootfs selecionado: $F"
curl --retry 3 --retry-all-errors -fsSL "$B/$F" -o "$W/rootfs.bin"
curl --retry 3 --retry-all-errors -fsSL "$B/$F.sha256" -o "$W/rootfs.sha256"
EXPECTED=$(awk 'NR==1 {print $1}' "$W/rootfs.sha256")
[ "${#EXPECTED}" -eq 64 ] || { echo "checksum SHA-256 do Alpine inválido"; exit 1; }
printf '%s  %s\n' "$EXPECTED" "$W/rootfs.bin" | sha256sum -c -

# 3) tudo certo: agora sim copia para o app
cp "$W/libproot.so" "$W/libproot-loader.so" "$JNI/"; cp "$W/rootfs.bin" "$APP/assets/rootfs.bin"
cp native/ShellPlugin.java "$PKG/ShellPlugin.java"
bash native/mainactivity.sh
echo "Linux embutido adicionado ao projeto Android."
