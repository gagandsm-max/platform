# Test-only synthetic device image. Never part of a shipped Core/Sensor package.
FROM python:3.12.8-slim-bookworm
RUN python -m pip install --no-cache-dir snmpsim==1.2.1 cryptography==46.0.3
COPY oracle.py /opt/poc/oracle.py
COPY variation /opt/poc/variation
COPY simulator/entrypoint.py /opt/poc/entrypoint.py
ENV PYTHONPATH=/opt/poc PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
USER 10001:10001
ENTRYPOINT ["python", "/opt/poc/entrypoint.py"]
