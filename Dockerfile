FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml ./
COPY billing-domain ./billing-domain
COPY billing-service ./billing-service
COPY customer-service ./customer-service
COPY catalog-service ./catalog-service
COPY gateway ./gateway
RUN --mount=type=cache,target=/root/.m2 mvn -B -DskipTests package

FROM eclipse-temurin:21-jre-noble
RUN groupadd --system billing && useradd --system --gid billing --home-dir /app billing
WORKDIR /app
ARG MODULE=billing-service
COPY --from=build --chown=billing:billing /workspace/${MODULE}/target/*.jar /app/app.jar
RUN mkdir -p /app/logs /app/nacos && chown billing:billing /app /app/logs /app/nacos
USER billing
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70.0 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
