#!/usr/bin/env sh
set -e
DIRNAME=$(dirname "$0")
APP_HOME="$DIRNAME"
exec gradle "$@"
