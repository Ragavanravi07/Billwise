FROM maven:3.9-eclipse-temurin-17-alpine AS builder
WORKDIR /build

COPY docker-maven-settings.xml /root/.m2/settings.xml
COPY pom.xml .
COPY common-lib/pom.xml common-lib/
COPY eureka-server/pom.xml eureka-server/
COPY api-gateway/pom.xml api-gateway/
COPY auth-service/pom.xml auth-service/
COPY invoice-service/pom.xml invoice-service/
COPY gst-engine/pom.xml gst-engine/
RUN mvn -B -pl common-lib,api-gateway -am dependency:go-offline || true

COPY common-lib/src common-lib/src
COPY api-gateway/src api-gateway/src
RUN mvn -B -DskipTests -pl api-gateway -am package && cp api-gateway/target/api-gateway-*.jar /tmp/app.jar

FROM eclipse-temurin:17-jre-alpine
WORKDIR /app
RUN apk add --no-cache curl
COPY --from=builder /tmp/app.jar app.jar
EXPOSE 8081
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -Dserver.port=${PORT:-8081} -jar app.jar"]
