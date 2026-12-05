FROM scratch
COPY bin/measurements-api /measurements-api
ENTRYPOINT ["/measurements-api"]
