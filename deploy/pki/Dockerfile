FROM alpine:3.20
RUN apk add --no-cache openssl bash
COPY dev-ca.sh /usr/local/bin/dev-ca.sh
ENTRYPOINT ["bash", "/usr/local/bin/dev-ca.sh"]
