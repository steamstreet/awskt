# The mock's image: Python, and `ip` to turn off delayed ACKs. See measure.py.
FROM python:3.13-slim
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends iproute2 && rm -rf /var/lib/apt/lists/*
