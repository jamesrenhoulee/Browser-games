#!/usr/bin/env bash
# Clones the C++ sources the NDK build needs into android-app/third_party/.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p third_party && cd third_party
CT2_TAG=v4.6.0
SPM_TAG=v0.2.0
[ -d CTranslate2 ]    || git clone --depth 1 --branch "$CT2_TAG" --recurse-submodules --shallow-submodules https://github.com/OpenNMT/CTranslate2 CTranslate2
[ -d sentencepiece ]  || git clone --depth 1 --branch "$SPM_TAG" https://github.com/google/sentencepiece sentencepiece
