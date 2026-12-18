# Sandboxed Android builder. Built once WITH network (to warm the dependency cache for the
# allowlisted template dependencies), then run per-build with --network=none.
FROM eclipse-temurin:17-jdk-jammy

ARG GRADLE_VERSION=8.14.3
ENV ANDROID_HOME=/opt/android-sdk
ENV PATH=$PATH:/opt/gradle/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/build-tools/36.0.0

RUN apt-get update && apt-get install -y --no-install-recommends unzip curl ca-certificates && rm -rf /var/lib/apt/lists/*
# Supply the official Android command-line tools URL and Gradle distribution at build time and verify their checksums
# against the values published by Google / Gradle (see backend/README.md).
COPY vendor/ /tmp/vendor/
RUN unzip -q /tmp/vendor/commandlinetools.zip -d $ANDROID_HOME/cmdline-tools && mv $ANDROID_HOME/cmdline-tools/cmdline-tools $ANDROID_HOME/cmdline-tools/latest \
 && unzip -q /tmp/vendor/gradle-${GRADLE_VERSION}-bin.zip -d /opt && mv /opt/gradle-${GRADLE_VERSION} /opt/gradle \
 && yes | sdkmanager --licenses >/dev/null && sdkmanager "platforms;android-36" "build-tools;36.0.0" "platform-tools"

# Warm the offline cache using the TOOLBOX AI template project (same pinned dependencies the app generates).
COPY warmup-project/ /tmp/warmup/
RUN cd /tmp/warmup && GRADLE_USER_HOME=/opt/gradle-cache gradle --no-daemon assembleDebug assembleRelease lintDebug testDebugUnitTest && rm -rf /tmp/warmup \
 && chmod -R a+rX /opt/gradle-cache

COPY build.sh /opt/build.sh
RUN chmod 755 /opt/build.sh && useradd -u 10001 -m builder
USER 10001
