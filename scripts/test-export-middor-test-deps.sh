#!/usr/bin/env bash
# Compatibility entry point for the renamed dependency exporter.
set -euo pipefail
exec bash "$(dirname "${BASH_SOURCE[0]}")/test-export-middor-deps.sh" "$@"
