# syntax=docker/dockerfile:1.7
# Vue 3 화면 공용 Dockerfile. 빌드 컨텍스트는 저장소 루트다.
#   APP_DIR = 화면 디렉터리 (package.json이 있는 곳). 실행 시 API_UPSTREAM=백엔드 host:port (/api/ 프록시 대상)
#   docker build -f build-support/docker/vue.Dockerfile --build-arg APP_DIR=l35-dmz/spec04-site-stack/console/ui .
FROM node:20-alpine AS build
ARG APP_DIR
WORKDIR /w
COPY ${APP_DIR}/package.json ${APP_DIR}/package-lock.json* ./
RUN --mount=type=cache,target=/root/.npm if [ -f package-lock.json ]; then npm ci; else npm install; fi
COPY ${APP_DIR}/ ./
RUN npm run build

FROM nginx:1.27-alpine
COPY build-support/docker/nginx.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /w/dist /usr/share/nginx/html
