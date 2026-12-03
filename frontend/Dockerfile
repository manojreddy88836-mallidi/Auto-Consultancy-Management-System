# Frontend Dockerfile
FROM node:20-alpine AS build
WORKDIR /app
COPY package*.json ./
RUN npm ci
COPY . .
RUN npm run build

FROM nginx:alpine
COPY --from=build /app/dist /usr/share/nginx/html
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY configure-nginx.sh /docker-entrypoint.d/40-configure-nginx.sh
RUN sed -i 's/\r$//' /docker-entrypoint.d/40-configure-nginx.sh && chmod +x /docker-entrypoint.d/40-configure-nginx.sh
EXPOSE 80
CMD ["nginx", "-g", "daemon off;"]
