FROM python:3.12-alpine

RUN apk add --no-cache openssl \
    && addgroup -S app \
    && adduser -S -G app app

WORKDIR /app
COPY --chown=app:app web/ /app/

USER app

ENV HOST=0.0.0.0 \
    PORT=8080 \
    PYTHONDONTWRITEBYTECODE=1

EXPOSE 8080

CMD ["python", "-u", "server.py"]
