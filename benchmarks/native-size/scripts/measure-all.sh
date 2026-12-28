#!/usr/bin/env bash
# Every published measurement, one after another. About 20 minutes.
set -uo pipefail
m="$(dirname "$0")/measure.py"
native=baseline,sdk-baseline,awskt-dynamodb,sdk-dynamodb,awskt-three,sdk-three,rust-dynamodb,rust-dynamodb-size
dynamo=jvm-awskt-dynamodb,jvm-sdk-dynamodb,awskt-dynamodb,sdk-dynamodb,rust-dynamodb-size
"$m" --tag cpus-0.3 --cpus 0.3 --only $dynamo --starts 25 --warm 201 201 201
"$m" --tag cpus-1.0 --cpus 1.0 --only $dynamo --starts 25 --warm 201 201 201
"$m" --tag one-core --starts 50 --warm 201 201 201 201 201 2001 2001 2001
"$m" --tag http --schemes http --only $native --starts 50 --warm 201 201 201
"$m" --tag small-ca --small-ca --only $native --starts 20 --warm 201 201
"$m" --tag delayed-ack --delayed-ack --only $native --starts 20 --warm 201 201
