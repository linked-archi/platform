ARG BUILD_JDK_IMAGE
ARG TOMCAT_IMAGE
FROM ${BUILD_JDK_IMAGE} AS build
WORKDIR /build
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY app/build.gradle.kts app/
COPY hosted/build.gradle.kts hosted/
COPY integration/build.gradle.kts integration/
COPY qualification/rules/build.gradle.kts qualification/rules/
COPY app/src app/src
COPY integration/src integration/src
RUN ./gradlew --no-daemon --console=plain :integration:shadowJar :integration:dependencyReport

FROM ${TOMCAT_IMAGE}
COPY --from=build /build/integration/build/libs/rdf4j-http-proof.jar /opt/proof/proof.jar
COPY --from=build /build/integration/build/dependencies.txt /opt/proof/dependencies.txt
ENTRYPOINT ["java", "-Xmx512m", "-jar", "/opt/proof/proof.jar"]
