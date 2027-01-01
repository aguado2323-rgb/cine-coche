#!/usr/bin/env bash
set -eu
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
javac -d "$tmp" app/src/main/java/com/varina/cinecoche/JourneyPolicy.java app/src/main/java/com/varina/cinecoche/Transfer.java tests/JourneyPolicyTest.java
java -cp "$tmp" com.varina.cinecoche.JourneyPolicyTest
