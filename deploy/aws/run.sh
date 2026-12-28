#!/bin/sh
# Lambda handler: the Lambda Web Adapter layer runs this during the function's init phase and forwards
# each request to Spring Boot on port 8080 once /actuator/health answers. With SnapStart, that happens
# once per published version; later cold starts restore the started app from a snapshot.
# Serial GC suits a single-request-at-a-time process; tiered compilation stops at C1 because the work
# is waiting on Groq, Gemini and DynamoDB, not on CPU.
cd "$(dirname "$0")" || exit 1
exec java -XX:+TieredCompilation -XX:TieredStopAtLevel=1 -XX:+UseSerialGC -XX:MaxRAMPercentage=70 \
  -Djava.awt.headless=true -jar app/app.jar
