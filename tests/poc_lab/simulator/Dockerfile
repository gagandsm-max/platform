# Test-only synthetic device image. Never part of a shipped Core/Sensor package.
FROM python:3.12-slim@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1
COPY simulator/requirements.txt /tmp/poc-simulator-requirements.txt
RUN python -m pip install --no-cache-dir -r /tmp/poc-simulator-requirements.txt
COPY oracle.py /opt/poc/oracle.py
COPY variation /opt/poc/variation
COPY simulator/entrypoint.py /opt/poc/entrypoint.py
ENV PYTHONPATH=/opt/poc PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
USER 10001:10001
ENTRYPOINT ["python", "/opt/poc/entrypoint.py"]
