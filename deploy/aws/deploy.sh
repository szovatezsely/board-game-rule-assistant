#!/usr/bin/env bash
# Builds the two Lambda packages and deploys the stack with CloudFormation.
#
#   ./deploy/aws/deploy.sh               build, upload and deploy
#   ./deploy/aws/deploy.sh --build-only  only build deploy/aws/build/{api,tts}.zip
#
# Needs Docker, zip, jq and the AWS CLI. Reads the settings from .env (GROQ_API_KEY and APP_PASSWORD
# are required; GEMINI_API_KEY recommended); secrets are passed as hidden stack parameters and never
# printed. Optional environment variables:
#   AWS_PROFILE   AWS CLI profile to use
#   AWS_REGION    region to deploy to (default: eu-central-1)
#   STACK_NAME    CloudFormation stack and Lambda function name (default: rulebook-assistant)
#   AWS_CLI       AWS CLI command (default: aws), e.g. "mise x aqua:aws/aws-cli -- aws"
#   ENV_FILE      settings file (default: .env in the repository root)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
HERE="$ROOT/deploy/aws"
BUILD="$HERE/build"
STACK_NAME="${STACK_NAME:-rulebook-assistant}"
REGION="${AWS_REGION:-eu-central-1}"
ENV_FILE="${ENV_FILE:-$ROOT/.env}"
read -r -a AWS_CMD <<< "${AWS_CLI:-aws}"

aws_() { "${AWS_CMD[@]}" --region "$REGION" "$@"; }

# Settings that only make sense for the local docker compose stack.
LOCAL_ONLY='^(APP_PORT|BACKEND_PORT|S3_PORT|POSTGRES_[A-Z_]*|DATABASE_[A-Z_]*|TTS_BASE_URL|TTS_MODE|WORKER_[A-Z_]*|STORAGE_[A-Z_]*|AWS_[A-Z_]*)$'

# Reads KEY=VALUE lines from the settings file into a JSON object (comments and blanks skipped,
# surrounding quotes removed, empty values left out).
settings_json() {
  local json='{}' line key value
  while IFS= read -r line || [[ -n "$line" ]]; do
    [[ "$line" =~ ^[[:space:]]*(#|$) ]] && continue
    [[ "$line" =~ ^[[:space:]]*([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]] || continue
    key="${BASH_REMATCH[1]}"
    value="${BASH_REMATCH[2]}"
    value="${value%"${value##*[![:space:]]}"}"
    if [[ "$value" =~ ^\"(.*)\"$ || "$value" =~ ^\'(.*)\'$ ]]; then value="${BASH_REMATCH[1]}"; fi
    [[ -z "$value" || "$key" =~ $LOCAL_ONLY ]] && continue
    json="$(jq -c --arg k "$key" --arg v "$value" '. + {($k): $v}' <<< "$json")"
  done < "$ENV_FILE"
  printf '%s' "$json"
}

build() {
  echo "==> Building the app package (backend + frontend)"
  rm -rf "$BUILD"
  mkdir -p "$BUILD"
  docker build -f "$ROOT/backend/Dockerfile" --target lambda-package --output "type=local,dest=$BUILD/api" "$ROOT"
  install -m 755 "$HERE/run.sh" "$BUILD/api/package/run.sh"
  (cd "$BUILD/api/package" && zip -qr -X ../../api.zip .)
  echo "    $BUILD/api.zip ($(du -h "$BUILD/api.zip" | cut -f1))"

  echo "==> Building the TTS package (Gemini TTS + Piper)"
  docker build --target lambda-export --output "type=local,dest=$BUILD/tts" "$ROOT/tts"
  (cd "$BUILD/tts/package" && zip -qr -X ../../tts.zip .)
  echo "    $BUILD/tts.zip ($(du -h "$BUILD/tts.zip" | cut -f1), $(du -sh "$BUILD/tts/package" | cut -f1) unpacked; Lambda allows 250M)"
}

# Uploads a package unless the bucket already holds the same bytes (the TTS package rarely changes);
# prints the S3 version to deploy. A single-part upload's ETag is the file's MD5.
upload() {
  local bucket="$1" key="$2" current
  current="$(aws_ s3api head-object --bucket "$bucket" --key "$key" --query '[ETag,VersionId]' --output text 2>/dev/null || true)"
  if [[ "$current" == "\"$(md5sum "$BUILD/$key" | cut -d' ' -f1)\""* ]]; then
    echo "    $key unchanged" >&2
    printf '%s' "${current##*[[:space:]]}"
  else
    aws_ s3api put-object --bucket "$bucket" --key "$key" --body "$BUILD/$key" --query VersionId --output text
  fi
}

deploy() {
  [[ -f "$ENV_FILE" ]] || { echo "Missing $ENV_FILE (copy .env.example)" >&2; exit 1; }
  local settings
  settings="$(settings_json)"
  for required in GROQ_API_KEY APP_PASSWORD; do
    if [[ "$(jq -r --arg k "$required" '.[$k] // ""' <<< "$settings")" == "" ]]; then
      echo "$required must be set in $ENV_FILE before deploying" >&2
      exit 1
    fi
  done

  local account bucket api_version tts_version url config_hash
  account="$(aws_ sts get-caller-identity --query Account --output text)"
  bucket="$STACK_NAME-deploy-$account-$REGION"

  # CloudFormation creates these Lambdas from S3. The bucket is versioned so a failed update can roll
  # back to the previous package; older packages are deleted automatically.
  if ! aws_ s3api head-bucket --bucket "$bucket" >/dev/null 2>&1; then
    echo "==> Creating deployment bucket $bucket"
    if [[ "$REGION" == "us-east-1" ]]; then
      aws_ s3api create-bucket --bucket "$bucket" >/dev/null
    else
      aws_ s3api create-bucket --bucket "$bucket" --create-bucket-configuration "LocationConstraint=$REGION" >/dev/null
    fi
    aws_ s3api put-public-access-block --bucket "$bucket" --public-access-block-configuration \
      BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
    aws_ s3api put-bucket-versioning --bucket "$bucket" --versioning-configuration Status=Enabled
    aws_ s3api put-bucket-lifecycle-configuration --bucket "$bucket" --lifecycle-configuration \
      '{"Rules":[{"ID":"keep-recent-packages","Status":"Enabled","Filter":{},"NoncurrentVersionExpiration":{"NoncurrentDays":1,"NewerNoncurrentVersions":2}}]}' >/dev/null
  fi

  echo "==> Uploading the packages"
  api_version="$(upload "$bucket" api.zip)"
  tts_version="$(upload "$bucket" tts.zip)"

  # Secrets go through a private temporary file rather than the command line.
  PARAMS_FILE="$(mktemp)"
  chmod 600 "$PARAMS_FILE"
  trap 'rm -f "$PARAMS_FILE"' EXIT
  # Changes whenever the settings or the template do. It is shown on the Lambda version, so it is a
  # truncated hash: it cannot be turned back into the settings.
  config_hash="$( { cat "$HERE/template.yaml"; printf '%s' "$settings"; } | sha256sum | cut -c1-16)"

  jq -n \
    --arg bucket "$bucket" --arg apiVersion "$api_version" --arg ttsVersion "$tts_version" \
    --arg configHash "$config_hash" \
    --arg settings "$settings" \
    --arg gemini "$(jq -r '.GEMINI_API_KEY // ""' <<< "$settings")" \
    --arg ttsModel "$(jq -r '.GEMINI_TTS_MODEL // "gemini-3.8-flash-tts"' <<< "$settings")" \
    '[
      "CodeBucket=\($bucket)", "ApiCodeKey=api.zip", "ApiCodeVersion=\($apiVersion)", "ConfigHash=\($configHash)",
      "TtsCodeKey=tts.zip", "TtsCodeVersion=\($ttsVersion)",
      "AppSettings=\($settings)", "GeminiApiKey=\($gemini)", "GeminiTtsModel=\($ttsModel)"
    ]' > "$PARAMS_FILE"

  # A first deploy that failed leaves an empty stack behind that can only be deleted, not updated.
  if [[ "$(aws_ cloudformation describe-stacks --stack-name "$STACK_NAME" --query 'Stacks[0].StackStatus' \
          --output text 2>/dev/null || true)" == "ROLLBACK_COMPLETE" ]]; then
    echo "==> Removing the failed first attempt of stack $STACK_NAME"
    aws_ cloudformation delete-stack --stack-name "$STACK_NAME"
    aws_ cloudformation wait stack-delete-complete --stack-name "$STACK_NAME"
  fi

  echo "==> Deploying stack $STACK_NAME to $REGION (publishing a SnapStart version takes a few minutes)"
  aws_ cloudformation deploy \
    --stack-name "$STACK_NAME" \
    --template-file "$HERE/template.yaml" \
    --capabilities CAPABILITY_IAM \
    --no-fail-on-empty-changeset \
    --parameter-overrides "file://$PARAMS_FILE"

  url="$(aws_ cloudformation describe-stacks --stack-name "$STACK_NAME" \
    --query "Stacks[0].Outputs[?OutputKey=='Url'].OutputValue" --output text)"
  echo "==> Deployed: $url"
  echo "    (a newly created CloudFront distribution can take a few minutes to answer)"
}

build
if [[ "${1:-}" == "--build-only" ]]; then exit 0; fi
deploy
