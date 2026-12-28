#!/bin/bash
set -euo pipefail

cd "$(dirname "$0")/.."
if [[ $# -eq 0 ]]; then set -- iPhone; fi
exec python3 -B tests/apple_simulator.py "$@"
