#!/usr/bin/env sh
# Gradle wrapper script (simplified). If gradle-wrapper.jar is missing,
# run: gradle wrapper --gradle-version 8.7
APP_HOME=$(dirname "$0")
exec gradle "$@"
