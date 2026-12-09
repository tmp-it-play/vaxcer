---
description: 이벤트루프 실행, @Blocking, 블로킹 감지, 요청 컨텍스트
---

# 실행 모델

## 이벤트루프

Netty는 이벤트 루프 스레드에서 요청을 받습니다. 일반 핸들러와 `suspend` 핸들러 모두 기본적으로 같은 이벤트 루프에서 실행됩니다. 코루틴이 일시 중단된 동안에는 스레드가 다른 요청을 처리할 수 있습니다. 코루틴은 재개될 때 같은 이벤트 루프로 돌아옵니다.

이벤트 루프 스레드 하나가 여러 연결을 담당합니다. 핸들러가 이 스레드에서 JDBC, `Thread.sleep`, 파일 I/O, 블로킹 HTTP 클라이언트를 호출하면 호출이 끝날 때까지 같은 이벤트 루프의 다른 요청도 기다립니다.

## 블로킹 코드

핸들러 전체가 블로킹이면 `@Blocking`을 붙입니다. 클래스에 붙이면 그 컨트롤러의 모든 핸들러에 적용됩니다.

`@Blocking` 핸들러가 스트리밍 응답을 반환하면 본문을 생산하는 Flow도 블로킹 워커 풀에서 실행됩니다. 소켓 쓰기는 이벤트 루프가 담당하며, 클라이언트가 연결을 끊으면 생산 코루틴도 취소됩니다.

```kotlin
@GetMapping("/report")
@Blocking
fun report(): Report = legacyJdbcDao.loadReport()
```

일부만 블로킹이면 `blocking { }`으로 감쌉니다.

```kotlin
@GetMapping("/files/{name}")
suspend fun file(@PathVariable name: String): ByteArray =
    blocking { Files.readAllBytes(Path.of("data", name)) }
```

`vaxcer.blocking.threads`는 블로킹 코드가 실행되는 워커 풀의 스레드 수입니다. 기본값은 64입니다.

## 블로킹 감지

이벤트 루프에서 코루틴이 스레드를 양보하지 않고 `vaxcer.blocking.warn-threshold`(기본 200ms) 이상 실행되면 해당 스레드의 스택 트레이스를 경고 로그에 기록합니다. 큐에서 대기한 시간은 제외합니다. 블로킹 감지는 운영 환경에서도 사용할 수 있으며 기본으로 켜져 있습니다. 끄려면 `vaxcer.blocking.detection = false`로 설정하세요.

## 요청 컨텍스트

요청마다 `RequestContext`를 코루틴 컨텍스트에 저장합니다. 요청 정보는 `ThreadLocal`에 의존하지 않으므로 코루틴이 다른 스레드에서 재개돼도 같은 값을 읽을 수 있습니다.

```kotlin
suspend fun audit() {
    val ctx = currentRequestContext()     // Throws outside a request. Use currentRequestContextOrNull() to get null.
    log.info("request {}", ctx.requestId)
    ctx["userId"] = 42                    // Request-scoped attribute
}
```

핸들러 파라미터로 `RequestContext`를 받아도 됩니다.

## 요청 ID 와 로그

들어온 `X-Request-Id`가 영숫자와 `-_.:`로 된 128자 이하 문자열이면 그대로 쓰고, 아니면 새로 만듭니다. 같은 값이 응답 헤더 `X-Request-Id`와 SLF4J MDC의 `requestId`에 들어갑니다.

```xml
<pattern>%d %-5level [%X{requestId}] %logger - %msg%n</pattern>
```

`withLoggingContext("orderId" to id) { ... }`로 블록 안에서 사용할 MDC 값을 추가합니다. 블록 안에서 코루틴이 다른 스레드로 이동해도 값은 유지됩니다.

## 연결 처리

- 한 연결의 요청은 순서대로 하나씩 처리합니다. HTTP/1.1 파이프라이닝 응답 순서가 보장됩니다.
- 클라이언트가 연결을 끊으면 처리 중인 핸들러 코루틴이 취소됩니다.
- HEAD 요청을 처리할 핸들러가 없으면 GET 핸들러를 실행하고 응답 본문을 생략합니다.

## 전송 계층

`v1.2.0` 이후 소스에서는 `vaxcer`가 Netty 서버 구현을 제공합니다. `io.vaxcer.netty.NettyHttpServer`를 직접 생성하는 앱은 `vaxcer-transport-netty` 의존성을 `vaxcer`로 바꾸세요.

JVM에서 `vaxcer.server.transport`의 기본값 `auto`는 사용 가능한 epoll(Linux) 또는 kqueue(macOS)를 선택하고, 둘 다 사용할 수 없으면 NIO를 사용합니다. `vaxcer`는 Linux와 macOS의 x86_64·aarch64용 네이티브 라이브러리를 기본으로 가져옵니다. io_uring은 `vaxcer.server.transport = "io_uring"`으로 지정하고 `io.netty:netty-transport-native-io_uring`을 추가해야 씁니다. 지정한 방식을 쓸 수 없으면 시작 시 이유와 필요한 의존성을 알립니다.

JDK 25에서 Netty가 네이티브 라이브러리를 로드할 때 `System::load` 경고가 표시될 수 있습니다. 클래스패스로 실행하는 앱에서 네이티브 접근을 허용하려면 JVM 옵션에 `--enable-native-access=ALL-UNNAMED`를 추가하세요. 이 권한은 클래스패스 전체에 적용됩니다. [JDK 네이티브 접근 설정](https://docs.oracle.com/en/java/javase/25/core/restricted-methods.html)

NIO만 쓰는 앱은 `application.toml`에 전송 방식을 지정하세요.

```toml
[vaxcer.server]
transport = "nio"
```

배포 파일에서 epoll과 kqueue용 바이너리도 빼려면 Gradle 의존성에서 두 모듈을 제외하세요. 다음은 현재 소스 트리의 예입니다.

```kotlin
dependencies {
    implementation(project(":vaxcer")) {
        exclude(group = "io.netty", module = "netty-transport-native-epoll")
        exclude(group = "io.netty", module = "netty-transport-native-kqueue")
    }
}
```
