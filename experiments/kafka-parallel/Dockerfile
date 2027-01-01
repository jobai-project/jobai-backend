FROM eclipse-temurin:21-jre
COPY app.jar /app.jar
COPY otel.jar /otel.jar
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app.jar"]
