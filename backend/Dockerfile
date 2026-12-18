FROM node:22-slim
WORKDIR /app
COPY package.json package-lock.json* ./
RUN npm ci --omit=dev || npm install --omit=dev
COPY dist ./dist
ENV NODE_ENV=production
USER node
EXPOSE 8080
CMD ["node", "dist/server.js"]
