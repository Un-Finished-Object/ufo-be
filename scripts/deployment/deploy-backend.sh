#!/usr/bin/env bash
set -Eeuo pipefail
: "${DOCKER_USERNAME:?DOCKER_USERNAME 환경 변수가 필요합니다.}"
: "${IMAGE_TAG:?IMAGE_TAG 환경 변수가 필요합니다.}"
umask 077
exec 3>&1
cd /home/ubuntu/ufo-backend
COMPOSE_FILE=./docker-compose.yml
ENV_FILE=./.env
BACKEND_NAME=ufo-backend
BACKEND_IMAGE_REPO="$DOCKER_USERNAME/ufo-backend"
ROLLBACK_IMAGE_REPO=ufo-backend-rollback
EXPECTED_IMAGE="$BACKEND_IMAGE_REPO:$IMAGE_TAG"
RECORD_LIMIT=10
COMMIT_TAG_PATTERN='[0-9a-f]{40}'
RECORD_NAME_PATTERN="$COMMIT_TAG_PATTERN\.[[:alnum:]]{8}"

mkdir -p .deploy
chmod 700 .deploy
exec 9>.deploy/deploy.lock
if ! flock -n 9; then
  echo 'PREFLIGHT_FAILED: 다른 배포가 실행 중입니다.'
  exit 1
fi
RECORD=$(mktemp -d ".deploy/${IMAGE_TAG}.XXXXXXXX")
IMAGE_OVERRIDE="$RECORD/image.yaml"
OLD_ID=''
OLD_RESTART_POLICY=''
ROLLBACK_TAG=''
REPLACEMENT_STARTED=false
DEPLOYED=false
FAILURE_RESULT=PREFLIGHT_FAILED
PHASE=preflight

compose() {
  docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" -f "$IMAGE_OVERRIDE" "$@"
}

wait_ready() {
  local container_id=$1 max_attempts=${2:-40} phase=${3:-$PHASE} address status attempt curl_exit
  address=$(docker port "$container_id" 8081/tcp 2>>"$RECORD/readiness.log") || return 1
  if [[ ! "$address" =~ ^127\.0\.0\.1:[0-9]+$ ]]; then
    echo '관리 포트를 호스트 127.0.0.1에만 연결해야 합니다.' >>"$RECORD/readiness.log"
    return 1
  fi
  for ((attempt = 1; attempt <= max_attempts; attempt++)); do
    curl_exit=0
    status=$(curl --silent --show-error --output /dev/null --write-out '%{http_code}' \
      --noproxy '*' --connect-timeout 2 --max-time 3 \
      "http://$address/actuator/health/readiness" 2>>"$RECORD/readiness.log") || curl_exit=$?
    printf '%s phase=%s container=%s attempt=%s/%s status=%s curl_exit=%s\n' \
      "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$phase" "$container_id" "$attempt" "$max_attempts" \
      "$status" "$curl_exit" >>"$RECORD/readiness.log"
    if [ "$curl_exit" -eq 0 ] && [ "$status" = 200 ] &&
        [ "$(docker inspect --format '{{.State.Running}}' "$container_id")" = true ]; then
      return 0
    fi
    if [ "$attempt" -lt "$max_attempts" ]; then sleep 2; fi
  done
  return 1
}

remove_replacement() {
  local current_id
  if ! current_id=$(docker inspect --format '{{.Id}}' "$BACKEND_NAME" 2>>"$RECORD/rollback.log"); then
    # 컨테이너가 없는 경우와 Docker 데몬 장애를 구분한다.
    docker info >>"$RECORD/rollback.log" 2>&1 || return 1
    return 0
  fi
  if [ "$current_id" = "$OLD_ID" ]; then return 0; fi
  printf '%s\n' "$current_id" >"$RECORD/replacement-container-id"
  if ! docker logs --timestamps --tail 200 "$current_id" >"$RECORD/replacement.log" 2>&1; then
    echo '애플리케이션 로그 수집 실패, 컨테이너 제거와 복구를 계속합니다.' >>"$RECORD/rollback.log"
  fi
  docker inspect "$current_id" >"$RECORD/replacement-container.json" 2>>"$RECORD/rollback.log" || true
  docker rm -f "$current_id" >>"$RECORD/rollback.log" 2>&1
}

restore_previous() {
  remove_replacement || return 1
  local previous_name
  previous_name=$(docker inspect --format '{{.Name}}' "$OLD_ID" 2>>"$RECORD/rollback.log") || return 1
  if [ "$previous_name" != "/$BACKEND_NAME" ]; then
    docker rename "$OLD_ID" "$BACKEND_NAME" >>"$RECORD/rollback.log" 2>&1 || return 1
  fi
  docker update --restart="$OLD_RESTART_POLICY" "$OLD_ID" >>"$RECORD/rollback.log" 2>&1 || return 1
  docker start "$OLD_ID" >>"$RECORD/rollback.log" 2>&1 || return 1
  wait_ready "$OLD_ID" 40 rollback
}

cleanup_containers() {
  local containers id name record_name snapshot recorded_id
  containers=$(docker container ls --all --no-trunc \
    --filter "name=^/${BACKEND_NAME}-rollback-" --filter 'label=com.docker.compose.service=backend-server' \
    --format '{{.ID}} {{.Names}}') || return 1
  while read -r id name; do
    if [ -z "$id" ] || [ "$id" = "$NEW_ID" ] || [ "$id" = "$OLD_ID" ]; then continue; fi
    if [[ ! "$name" =~ ^${BACKEND_NAME}-rollback-($RECORD_NAME_PATTERN)$ ]]; then continue; fi
    record_name=${BASH_REMATCH[1]}
    snapshot=".deploy/$record_name/previous-container-id"
    if [[ -L ".deploy/$record_name" || -L "$snapshot" || ! -f "$snapshot" ]]; then continue; fi
    recorded_id=$(cat -- "$snapshot") || return 1
    if [ "$recorded_id" != "$id" ]; then continue; fi
    docker container rm "$id" || return 1
  done <<<"$containers"
}

cleanup_images() {
  local images repository tag ref
  images=$(docker image ls --format '{{.Repository}} {{.Tag}}') || return 1
  while read -r repository tag; do
    ref="$repository:$tag"
    if [ "$ref" = "$EXPECTED_IMAGE" ] || [ "$ref" = "$ROLLBACK_TAG" ]; then continue; fi
    if { [ "$repository" = "$BACKEND_IMAGE_REPO" ] && [[ "$tag" =~ ^$COMMIT_TAG_PATTERN$ ]]; } ||
        { [ "$repository" = "$ROLLBACK_IMAGE_REPO" ] && [[ "$tag" =~ ^$COMMIT_TAG_PATTERN-[0-9a-f]{12}$ ]]; }; then
      docker image rm --no-prune "$ref" || return 1
    fi
  done <<<"$images"
}

cleanup_records() {
  local records path kept=1
  records=$(find .deploy -mindepth 1 -maxdepth 1 -type d -printf '%T@ %p\n' | LC_ALL=C sort -nr) || return 1
  while read -r _ path; do
    if [ "$path" = "$RECORD" ] || [[ ! "$path" =~ ^\.deploy/$RECORD_NAME_PATTERN$ ]]; then continue; fi
    if [ "$kept" -lt "$RECORD_LIMIT" ]; then
      kept=$((kept + 1))
      continue
    fi
    printf 'Removing deployment record %s\n' "$path"
    rm -r -- "$path" || return 1
  done <<<"$records"
}

cleanup_deployment() {
  cleanup_containers && cleanup_images && cleanup_records
}

finish() {
  local exit_code=$? result=$FAILURE_RESULT
  trap - EXIT
  trap '' INT TERM
  if [ "$exit_code" -eq 0 ] || [ "$DEPLOYED" = true ]; then return; fi
  set +e
  if [ "$REPLACEMENT_STARTED" = true ]; then
    if [ -n "$OLD_ID" ]; then
      if restore_previous; then result=ROLLBACK_SUCCEEDED
      else result=ROLLBACK_FAILED; fi
    elif remove_replacement; then result=FIRST_DEPLOY_FAILED
    else result=ROLLBACK_FAILED; fi
  fi
  printf '%s\n' "$result" >"$RECORD/result"
  echo "DEPLOY_FAILED phase=$PHASE result=$result record=$RECORD" >&3
  exit "$exit_code"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

test -f "$ENV_FILE"
test -f "$COMPOSE_FILE"
docker info >"$RECORD/preflight.log" 2>&1
printf 'services:\n  backend-server:\n    image: "%s"\n' "$EXPECTED_IMAGE" >"$IMAGE_OVERRIDE"
compose config --quiet >>"$RECORD/preflight.log" 2>&1

PHASE=pull
if ! compose pull backend-server >"$RECORD/pull.log" 2>&1; then
  FAILURE_RESULT=PULL_FAILED
  exit 1
fi
NEW_IMAGE_ID=$(docker image inspect --format '{{.Id}}' "$EXPECTED_IMAGE")
printf 'services:\n  backend-server:\n    image: "%s"\n' "$NEW_IMAGE_ID" >"$IMAGE_OVERRIDE"

PHASE=snapshot
OLD_ID=$(docker container ls --all --quiet --no-trunc --filter "name=^/${BACKEND_NAME}$")
if [ -n "$OLD_ID" ]; then
  test "$(docker inspect --format '{{index .Config.Labels "com.docker.compose.service"}}' "$OLD_ID")" = backend-server
  test "$(docker inspect --format '{{.State.Running}}' "$OLD_ID")" = true
  wait_ready "$OLD_ID" 1
  OLD_IMAGE_ID=$(docker inspect --format '{{.Image}}' "$OLD_ID")
  printf '%s\n' "$OLD_ID" >"$RECORD/previous-container-id"
  printf '%s\n' "$OLD_IMAGE_ID" >"$RECORD/previous-image-id"
  docker inspect "$OLD_ID" >"$RECORD/previous-container.json" 2>>"$RECORD/preflight.log"
  OLD_RESTART_POLICY=$(docker inspect --format '{{.HostConfig.RestartPolicy.Name}}' "$OLD_ID")
  case "$OLD_RESTART_POLICY" in
    no|always|unless-stopped) ;;
    on-failure)
      RETRY_COUNT=$(docker inspect --format '{{.HostConfig.RestartPolicy.MaximumRetryCount}}' "$OLD_ID")
      [[ "$RETRY_COUNT" =~ ^[0-9]+$ ]]
      OLD_RESTART_POLICY="on-failure:$RETRY_COUNT"
      ;;
    *) exit 1 ;;
  esac
  printf '%s\n' "$OLD_RESTART_POLICY" >"$RECORD/previous-restart-policy"
  ROLLBACK_TAG="$ROLLBACK_IMAGE_REPO:${IMAGE_TAG}-${OLD_ID:0:12}"
  docker image tag "$OLD_IMAGE_ID" "$ROLLBACK_TAG"
  printf '%s\n' "$ROLLBACK_TAG" >"$RECORD/previous-image-tag"
fi

PHASE=replace
REPLACEMENT_STARTED=true
if [ -n "$OLD_ID" ]; then
  # 호스트 재시작 때 보관한 컨테이너가 함께 켜지는 것을 막는다.
  docker update --restart=no "$OLD_ID" >"$RECORD/stop.log" 2>&1
  docker stop "$OLD_ID" >>"$RECORD/stop.log" 2>&1
  docker rename "$OLD_ID" "${BACKEND_NAME}-rollback-${RECORD##*/}" >>"$RECORD/stop.log" 2>&1
fi
# up을 쓰면 서비스 라벨이 같은 복구용 컨테이너도 교체될 수 있다.
compose run --no-deps --service-ports --use-aliases --pull never \
  --detach --interactive=false -T --name "$BACKEND_NAME" backend-server >"$RECORD/create.log" 2>&1
NEW_ID=$(docker inspect --format '{{.Id}}' "$BACKEND_NAME")
printf '%s\n' "$NEW_ID" >"$RECORD/replacement-container-id"
test "$(docker inspect --format '{{.Image}}' "$NEW_ID")" = "$NEW_IMAGE_ID"
# compose run은 서비스의 재시작 정책을 초기화한다.
docker update --restart=unless-stopped "$NEW_ID" >>"$RECORD/create.log" 2>&1
test "$(docker inspect --format '{{.HostConfig.RestartPolicy.Name}}' "$NEW_ID")" = unless-stopped
PHASE=readiness
wait_ready "$NEW_ID"

printf 'DEPLOY_SUCCEEDED\n' >"$RECORD/result"
DEPLOYED=true
echo "DEPLOY_SUCCEEDED record=$RECORD"
if ! cleanup_deployment >"$RECORD/cleanup.log" 2>&1; then
  echo "CLEANUP_FAILED record=$RECORD"
fi
