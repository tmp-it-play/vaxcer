---
description: Flow 응답 (JSON 배열, NDJSON, SSE), 요청 본문 스트리밍, 백프레셔
---

# 스트리밍

## 응답

핸들러가 `Flow<T>`를 반환하면 서버는 각 요소가 준비되는 대로 HTTP 청크로 보냅니다. 응답 형식은 요소의 타입과 요청의 `Accept` 헤더로 결정합니다.

| 요소 타입 | 기본 응답 형식 |
|---|---|
| `ServerSentEvent` | `text/event-stream` (SSE) |
| `String` | `text/plain`, 받은 문자열 그대로 |
| `ByteArray` | `application/octet-stream`, 바이트 그대로 |
| 그 밖 | `application/json`, JSON 배열 |

`Accept`를 생략하거나 `*/*`만 보내면 기본 형식을 사용합니다. 일반 `Flow`는 SSE와 줄마다 JSON 하나를 담는 `application/x-ndjson`도 제공합니다. `Flow<ServerSentEvent<T>>`는 SSE만 제공합니다. `ResponseEntity`에 `Content-Type`을 직접 지정하면 해당 형식만 제공합니다.

각 형식에는 가장 구체적으로 일치하는 범위의 가중치(`q`, 기본값 1)를 적용합니다. 서버는 가중치가 가장 높은 형식을 선택하고 `q=0`인 형식은 제외합니다. 예를 들어 `flowOf(1, 2)`에 `Accept: application/json, text/event-stream;q=0`을 보내면 본문은 `[1,2]`입니다. 허용한 형식이 하나도 없으면 서버는 `406 Not Acceptable`을 반환합니다. 캐시가 형식별로 응답을 구분할 수 있도록 스트리밍 응답에 `Vary: Accept`를 추가합니다.

```kotlin
@GetMapping("/orders/export")
fun export(): Flow<Order> = orderRepository.streamAll()      // The client's Accept header selects a JSON array or NDJSON.

@GetMapping("/prices")
fun prices(): Flow<ServerSentEvent<Price>> =
    priceFeed.map { ServerSentEvent(it, event = "price", id = it.seq.toString()) }
```

`ServerSentEvent(data, event, id, retry, comment)`로 이벤트를 만듭니다. `data`가 문자열이면 그대로 보내고, 다른 타입이면 JSON으로 변환합니다. `comment`만 담은 이벤트로 연결을 유지할 수 있습니다.

- 클라이언트가 데이터를 읽는 속도가 느려 쓰기 버퍼가 차면 `Flow` 수집을 잠시 멈춥니다.
- 클라이언트가 연결을 끊으면 수집을 취소합니다.
- 서버는 상태 줄과 헤더를 먼저 보냅니다. 이후 `Flow` 수집 중에 예외가 발생하면 상태 코드를 바꿀 수 없어 연결을 닫습니다. 조회나 검증 실패를 일반 오류 응답으로 보내려면 `Flow`를 반환하기 전에 해당 작업을 마치세요.
- 상태와 헤더를 바꾸려면 `ResponseEntity<Flow<T>>`를 반환합니다.

바이트 청크를 직접 만들 때는 `HttpResponse.stream(chunks, contentType)`을 사용하세요.

## 요청 본문

`@RequestBody` 파라미터에 아래 타입을 지정하면 본문 전체가 도착하기 전에 읽기 시작합니다. 일반 본문 한도(`vaxcer.server.max-content-length`)는 이 요청에 적용되지 않습니다. 스트리밍 한도는 `vaxcer.server.max-streaming-content-length`로 지정하며 기본값은 무제한입니다. 한도를 넘으면 413으로 응답합니다.

| 타입 | 값 |
|---|---|
| `Flow<ByteArray>` | 받은 청크 |
| `Flow<String>` | UTF-8 줄. 빈 줄은 건너뜁니다 |
| `Flow<T>` | NDJSON. 줄마다 `T`로 역직렬화 |
| `RequestBodyStream` | 청크와 `contentLength` |

```kotlin
@PostMapping("/files/{name}")
suspend fun upload(@PathVariable name: String, @RequestBody body: Flow<ByteArray>): Stored =
    storage.save(name, body)

@PostMapping("/events")   // Content-Type: application/x-ndjson
suspend fun ingest(@RequestBody @Valid events: Flow<Event>): Int {
    var count = 0
    events.collect { repository.insert(it); count++ }
    return count
}
```

- `Flow<T>`로 NDJSON을 받을 때 `Content-Type` 헤더는 생략하거나 `application/x-ndjson`, `application/jsonl`, `application/json-lines` 중 하나로 지정합니다. 그 밖의 값은 415 응답으로 처리합니다.
- JSON을 읽을 수 없는 줄이 있으면 400으로 응답하고 메시지에 줄 번호를 표시합니다. `@Valid` 검증에 실패하면 `[3].name`처럼 필드 이름 앞에 줄 번호를 붙입니다.
- 한 줄의 최대 크기는 10MB입니다.
- 본문은 한 번만 수집할 수 있습니다.
- 작은 본문을 한 번에 읽으려면 `stream.readAll(maxBytes)`를 호출하세요. 지정한 크기를 넘으면 413으로 응답합니다.

람다 라우트에서는 `post(path, streamingBody = true) { request -> request.bodyStream!! ... }`처럼 스트리밍을 켜고 본문을 읽습니다.

### 백프레셔

버퍼에 쌓인 요청 본문이 1MB를 넘으면 서버는 소켓 읽기를 멈춥니다. 핸들러가 본문을 소비해 남은 양이 256KB 아래로 줄면 다시 읽습니다.

### 본문을 다 읽지 않고 응답할 때

남은 본문이 2MB 이하라면 서버는 나머지를 받아서 버리고 연결을 유지합니다. `Content-Length`로 계산한 남은 양이 2MB를 넘으면 응답 후 연결을 닫습니다. 청크 전송에서는 추가로 받은 본문이 2MB를 넘거나 5초 안에 전송이 끝나지 않으면 연결을 닫습니다.

업로드 도중 클라이언트가 연결을 끊으면 본문을 읽던 코드에서 `IOException`이 발생합니다. `Expect: 100-continue`도 지원합니다.
