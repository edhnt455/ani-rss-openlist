# Aliyun ACR personal edition clones the Git repository and does not see
# the jar produced by GitHub Actions. Compile that jar in this stage.
FROM maven:3.9.16-eclipse-temurin-25 AS build
USER root
# The Node binary installed by frontend-maven-plugin needs libatomic.
RUN apt-get update \
    && apt-get install -y --no-install-recommends libatomic1 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY . .
RUN mvn -B package -DskipTests --file pom.xml \
    && test -s ani-rss-application/target/ani-rss.jar

FROM wushuo894/eclipse-temurin:27-jre-alpine
COPY docker/run.sh /run.sh
COPY docker/exec.sh /exec.sh
COPY --from=build /src/ani-rss-application/target/ani-rss.jar /usr/app/ani-rss.jar
WORKDIR /usr/app
VOLUME /config
ENV PUID=0 PGID=0 UMASK=022
ENV JAVA_OPTS="-Xms64m -Xmx512m -Xss256k -XX:+UseG1GC"
ENV SERVER_PORT=7789 CONFIG=/config TZ=Asia/Shanghai SWAGGER_ENABLED=false MCP_ENABLED=false
EXPOSE $SERVER_PORT
RUN sed -i 's/\r//g' /*.sh && chmod +x /*.sh
CMD ["/exec.sh"]
