# jade の取得とビルドも、この中で行います。手元に要るのは Docker だけです
FROM eclipse-temurin:25-jdk AS build
RUN apt-get update && apt-get install -y --no-install-recommends git && rm -rf /var/lib/apt/lists/*
ADD --checksum=sha256:e6501798a713f79efe290134032ee587b3ba2149447a07766b5ff6be22ff38ef \
  https://repo1.maven.org/maven2/org/scala-sbt/sbt-launch/2.1.3/sbt-launch-2.1.3.jar /opt/sbt-launch.jar
WORKDIR /src
COPY build.sbt ./
COPY project/build.properties project/
COPY src/main src/main
RUN java -Xmx3g -jar /opt/sbt-launch.jar outing/stage

FROM eclipse-temurin:25-jre
COPY --from=build /src/target/stage /app
RUN mkdir /data && chown 1000:1000 /data
USER 1000:1000
VOLUME /data
ENV LANG=C.UTF-8
ENTRYPOINT ["java", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "--sun-misc-unsafe-memory-access=allow", "-cp", "/app/*", "outing.Main"]
