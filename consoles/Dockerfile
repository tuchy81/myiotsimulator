# syntax=docker/dockerfile:1.7
# 콘솔 공용 Dockerfile. APP=hub-console | site-console, API_UPSTREAM=백엔드 host:port
FROM node:20-alpine AS build
ARG APP
WORKDIR /w
RUN corepack enable
COPY package.json pnpm-workspace.yaml tsconfig.base.json ./
COPY packages packages
COPY hub-console/package.json hub-console/package.json
COPY site-console/package.json site-console/package.json
RUN --mount=type=cache,target=/root/.local/share/pnpm/store pnpm install --no-frozen-lockfile
COPY . .
RUN pnpm --filter ${APP} build

FROM nginx:1.27-alpine
ARG APP
ARG API_UPSTREAM
ENV API_UPSTREAM=${API_UPSTREAM}
COPY nginx.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /w/${APP}/dist /usr/share/nginx/html
