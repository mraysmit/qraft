FROM sapmachine:27-jre-alpine

RUN apk upgrade --no-cache \
    && apk add --no-cache curl tzdata bash \
    && addgroup -g 1001 qraft \
    && adduser -D -u 1001 -G qraft qraft

WORKDIR /app
COPY target/qraft.jar /app/qraft.jar
COPY docker/docker-entrypoint.sh /docker-entrypoint.sh
COPY LICENSE NOTICE /usr/share/doc/qraft/
RUN chmod 0555 /docker-entrypoint.sh \
    && chmod 0444 /app/qraft.jar \
    && mkdir -p /app/logs /app/data \
    && chown qraft:qraft /app/logs /app/data

USER qraft
EXPOSE 8080 9080 8600/tcp 8600/udp

ENTRYPOINT ["/docker-entrypoint.sh"]
