# AWS publishes AWS Emulator as Linux packages only, so this wraps the latest one.
# Used by compose.yml and by the integration tests (backend/test/photochem/containers.clj).
FROM public.ecr.aws/amazonlinux/amazonlinux:2023-minimal
RUN curl -fsSLo /tmp/aws-emulator.rpm \
       "https://downloads.aws.com/aws-emulator/packages/aws-emulator/LTS/latest/aws-emulator-$(uname -m).rpm" \
    && rpm -i /tmp/aws-emulator.rpm && rm /tmp/aws-emulator.rpm \
    && mkdir -p /home/emulator/.aws/emulator/9297 && chown -R 1000 /home/emulator
USER 1000
ENV HOME=/home/emulator
ENV PATH=/opt/aws-emulator/bin:$PATH
ENV EMULATOR_TELEMETRY=off
EXPOSE 9297
HEALTHCHECK --interval=1s --timeout=5s --retries=60 \
  CMD curl -sf --cacert /home/emulator/.aws/emulator/9297/ca.pem https://127.0.0.1:9297/__admin/health
ENTRYPOINT ["aws-emulator", "-b", "0.0.0.0"]
