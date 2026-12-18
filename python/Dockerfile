FROM python:3.13-slim
WORKDIR /app
COPY pyproject.toml ./
COPY i2c ./i2c
RUN pip install --no-cache-dir .
CMD ["python", "-m", "i2c.cash_app", "run"]
