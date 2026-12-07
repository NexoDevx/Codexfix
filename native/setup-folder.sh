#!/bin/bash
# Obrigatório para workspace direto de pastas no Android: registra o Storage Access Framework (SAF).
set -e
PKG=android/app/src/main/java/com/codemobile/app
cp native/FolderPlugin.java "$PKG/FolderPlugin.java"
bash native/mainactivity.sh
