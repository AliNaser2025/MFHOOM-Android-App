#!/usr/bin/env bash
# Gradle wrapper script (Unix)
# This script delegates to the Gradle Wrapper JAR.
# It assumes the Gradle Wrapper JAR is located at gradle/wrapper/gradle-wrapper.jar
# In a real project, you would run './gradlew assembleDebug' etc.
DIR="$(cd "$(dirname "$0")" && pwd)"
java -classpath "$DIR/gradle/wrapper/gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain "$@"