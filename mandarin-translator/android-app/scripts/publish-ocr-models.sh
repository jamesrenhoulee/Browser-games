#!/usr/bin/env bash
# Republish the PP-OCRv3 ONNX models (from the rapidocr-onnxruntime wheel) as assets of
# release "ocr-models", so the app can download them from a stable public URL.
set -euo pipefail
TAG=ocr-models
export GH_REPO="${GH_REPO:-${GITHUB_REPOSITORY:-jamesrenhoulee/Browser-games}}"
if gh release view "$TAG" >/dev/null 2>&1; then echo "release $TAG exists; skipping"; exit 0; fi
W=$(mktemp -d); cd "$W"
python3 -m pip download --no-deps --no-cache-dir rapidocr-onnxruntime==1.2.3 -d whl >/dev/null
python3 -I - <<'PY'
import zipfile, glob
z = zipfile.ZipFile(glob.glob('whl/*.whl')[0])
for n in ('ch_PP-OCRv3_det_infer.onnx', 'ch_PP-OCRv3_rec_infer.onnx'):
    open(n, 'wb').write(z.read('rapidocr_onnxruntime/models/' + n))
PY
echo "3439588c030faea393a54515f51e983d8e155b19a2e8aba7891934c1cf0de526  ch_PP-OCRv3_det_infer.onnx
897a3ededb38fee0dae2c1ccee38241f37df202c9509e3abca02e9217c5ee615  ch_PP-OCRv3_rec_infer.onnx" | sha256sum -c -
cat > NOTICE.txt <<'N'
PP-OCRv3 Chinese/English text detection and recognition models (ONNX).
Source: PaddleOCR (PaddlePaddle authors), Apache License 2.0, as packaged by RapidOCR
(rapidocr-onnxruntime 1.2.3, Apache-2.0).
N
gh release create "$TAG" --title "OCR models (PP-OCRv3 ONNX)" \
  --notes "PaddleOCR PP-OCRv3 det+rec ONNX models used by the Translator app (Apache-2.0). See NOTICE.txt." \
  ch_PP-OCRv3_det_infer.onnx ch_PP-OCRv3_rec_infer.onnx NOTICE.txt
