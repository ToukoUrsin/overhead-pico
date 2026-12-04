#!/usr/bin/env bash
# Installs JDK17 + Android SDK 35 on a bare drun machine, then runs gradle.
set -euo pipefail
rm -rf out
if ! command -v java >/dev/null; then
  mkdir -p $HOME/jdk && curl -sSL https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse | tar xz -C $HOME/jdk --strip-components=1
  export JAVA_HOME=$HOME/jdk PATH=$HOME/jdk/bin:$PATH
fi
java -version 2>&1 | head -1
export ANDROID_HOME=$HOME/android-sdk ANDROID_SDK_ROOT=$HOME/android-sdk
if [ ! -d $ANDROID_HOME/platforms/android-35 ]; then
  mkdir -p $ANDROID_HOME/cmdline-tools
  curl -sSLo /tmp/ct.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
  unzip -q -o /tmp/ct.zip -d $ANDROID_HOME/cmdline-tools && rm -rf $ANDROID_HOME/cmdline-tools/latest && mv $ANDROID_HOME/cmdline-tools/cmdline-tools $ANDROID_HOME/cmdline-tools/latest
  yes | $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --licenses >/dev/null 2>&1 || true
  $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager "platforms;android-35" "build-tools;35.0.0" "platform-tools" >/dev/null
fi
echo "sdk.dir=$ANDROID_HOME" > local.properties
chmod +x gradlew
set +e
./gradlew --no-daemon -q "$@"
rc=$?
set -e
mkdir -p out && find app/build/outputs -name '*.apk' -exec cp {} out/ \; 2>/dev/null || true
mkdir -p out/test-results && cp -r app/build/test-results/. out/test-results/ 2>/dev/null || true
ls -la out
exit $rc
