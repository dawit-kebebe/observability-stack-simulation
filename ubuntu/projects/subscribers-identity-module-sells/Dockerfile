FROM eclipse-temurin:25-jdk-alpine AS builder
WORKDIR /build

ARG APP_CLASS=SimSalesServer

COPY ${APP_CLASS}.java .
RUN javac --release 25 -d /build/classes ${APP_CLASS}.java

FROM eclipse-temurin:25-jre-alpine AS runtime
WORKDIR /app

ARG APP_CLASS=SimSalesServer
ARG DATA_FILE=sim_sales.json
ARG PORT=8081

ENV APP_CLASS=${APP_CLASS} \
    DATA_FILE=${DATA_FILE} \
    PORT=${PORT}

RUN addgroup -S appgroup && adduser -S appuser -G appgroup \
    && mkdir -p /app/data \
    && chown -R appuser:appgroup /app

COPY --from=builder --chown=appuser:appgroup /build/classes /app/classes
COPY --chown=appuser:appgroup ${DATA_FILE} /app/data/${DATA_FILE}

WORKDIR /app/data
USER appuser

EXPOSE ${PORT}

CMD ["sh", "-c", "exec java -cp /app/classes ${APP_CLASS}"]