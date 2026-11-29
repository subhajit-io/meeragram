FROM node:22-alpine
WORKDIR /app
COPY package.json ./
COPY protocol ./protocol
COPY public ./public
COPY server ./server
EXPOSE 3777
ENV PORT=3777
CMD ["node", "server/relay.mjs"]
