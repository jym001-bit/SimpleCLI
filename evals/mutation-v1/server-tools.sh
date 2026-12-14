#!/usr/bin/env bash
# Install Java and Maven in a dedicated runner account's home directory.
set -euo pipefail

if [[ "$(id -u)" == 0 ]]; then
  printf '%s\n' "Run this script as the dedicated evaluation account." >&2
  exit 2
fi

tools_root="$HOME/tools"
maven_version=3.9.14
maven_archive="apache-maven-$maven_version-bin.tar.gz"
maven_base="https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/$maven_version"
jdk_metadata="https://api.adoptium.net/v3/assets/latest/17/hotspot?architecture=x64&image_type=jdk&os=linux&vendor=eclipse"

[[ "$(uname -m)" == "x86_64" ]]
umask 027
mkdir -p "$tools_root"
scratch="$(mktemp -d "$tools_root/download.XXXXXX")"
trap 'rm -rf -- "$scratch"' EXIT
cd "$scratch"

if [[ ! -x "$tools_root/java17/bin/java" ]]; then
  if [[ -e "$tools_root/java17" ]]; then
    printf '%s\n' "Java install directory exists but is incomplete." >&2
    exit 2
  fi
  curl -fsSL --retry 2 --connect-timeout 10 --max-time 60 "$jdk_metadata" -o jdk.json
  python3 -c 'import json; p=json.load(open("jdk.json"))[0]["binary"]["package"]; print(p["link"]); print(p["checksum"])' > jdk-package.txt
  mapfile -t jdk_package < jdk-package.txt
  [[ "${jdk_package[0]}" == https://github.com/adoptium/* ]]
  [[ "${jdk_package[1]}" =~ ^[[:xdigit:]]{64}$ ]]
  curl -fsSL --retry 2 --connect-timeout 10 --max-time 240 "${jdk_package[0]}" -o jdk.tar.gz
  printf '%s  %s\n' "${jdk_package[1]}" jdk.tar.gz | sha256sum -c -
  mkdir jdk
  tar -xzf jdk.tar.gz -C jdk --strip-components=1
  mv jdk "$tools_root/java17"
fi

if [[ ! -x "$tools_root/apache-maven-$maven_version/bin/mvn" ]]; then
  if [[ -e "$tools_root/apache-maven-$maven_version" ]]; then
    printf '%s\n' "Maven install directory exists but is incomplete." >&2
    exit 2
  fi
  curl -fsSL --retry 2 --connect-timeout 10 --max-time 120 "$maven_base/$maven_archive" -o "$maven_archive"
  curl -fsSL --retry 2 --connect-timeout 10 --max-time 30 "$maven_base/$maven_archive.sha512" -o maven.sha512
  read -r maven_digest _ < <(cat maven.sha512; printf '\n')
  [[ "$maven_digest" =~ ^[[:xdigit:]]{128}$ ]]
  printf '%s  %s\n' "$maven_digest" "$maven_archive" | sha512sum -c -
  tar -xzf "$maven_archive"
  mv "apache-maven-$maven_version" "$tools_root/"
fi

printf 'export JAVA_HOME=%q\nexport PATH=%q:"$PATH"\n' \
  "$tools_root/java17" "$tools_root/java17/bin:$tools_root/apache-maven-$maven_version/bin" > tools-env.sh
mv tools-env.sh "$tools_root/env.sh"
source "$tools_root/env.sh"
java -version
mvn -version
