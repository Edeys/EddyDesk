"""Fetch the pinned Android KWS runtime, including when building a fresh clone."""
import argparse
import sys

from build_native import Archive, NativeBuildError, ROOT, fetch


# The non-static release also bundles a shared ONNX runtime for ARM, which
# conflicts with the Java runtime used by the other on-device models.
SHERPA = Archive(
    "k2-fsa/sherpa-onnx", "2.0.4", "sherpa-onnx-2.0.4.aar",
    "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087",
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/"
    "sherpa-onnx-static-link-onnxruntime-2.0.4.aar",
)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true", help="verify an already downloaded AAR")
    args = parser.parse_args()
    try:
        fetch(SHERPA, ROOT / "app/libs", offline=args.offline)
    except (NativeBuildError, OSError) as error:
        print(f"Could not prepare Sherpa-ONNX: {error}", file=sys.stderr)
        return 1
    print(f"Verified {SHERPA.file} ({SHERPA.sha256})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
