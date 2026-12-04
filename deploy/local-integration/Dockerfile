FROM cnne/bellsoft/liberica-openjdk:17
ARG JAR_FILE
WORKDIR /app
COPY ${JAR_FILE} /app/application.jar
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=65 -DJM.LOG.PATH=/tmp/nacos-logs -DJM.SNAPSHOT.PATH=/tmp/nacos-snapshot"
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/application.jar"]
