---
description: KSP로 Vaxel 정의, 핸들러 호출 코드, 네이티브 이미지 메타데이터 생성하기
---

# KSP 코드 생성

`vaxcer-ksp`를 적용하면 컴파일할 때 Vaxel 등록과 핸들러 호출에 쓸 코드를 생성합니다. 네이티브 이미지에 필요한 리플렉션 정보도 함께 생성합니다.

| 생성물 | 용도 |
|---|---|
| Vaxel 정의 | 생성된 정의로 Vaxel을 등록합니다. 생성자를 직접 호출할 수 있는 Vaxel은 리플렉션 없이 생성합니다 |
| 핸들러 호출 코드 | 요청을 처리할 때 `Method.invoke`를 거치지 않고 핸들러 함수를 직접 호출합니다 |
| 네이티브 이미지 메타데이터 | [네이티브 이미지](./native-image) 빌드에 필요한 리플렉션 정보 |

```kotlin
plugins {
    kotlin("jvm") version "2.5.0"
    id("com.google.devtools.ksp") version "2.3.15"
}

kotlin { jvmToolchain(25) }

dependencies {
    implementation("io.github.vaxcer:vaxcer:1.4.0-SNAPSHOT")
    ksp("io.github.vaxcer:vaxcer-ksp:1.4.0-SNAPSHOT")
}
```

Gradle 설정을 추가한 뒤 앱을 시작하세요. 애플리케이션 코드는 그대로 쓸 수 있습니다. 아래 로그에서는 Vaxel 정의 12개를 불러왔고, 핸들러 8개 모두 생성된 호출 코드를 사용합니다.

```text
Using 12 generated Vaxel definitions; skipping classpath scanning
Registered 8 handlers, 8 with generated invokers
```

## 규칙

- 생성 코드를 사용할 때도 Vaxel의 등록 조건, `@Value`, 설정 바인딩, 주입 후보 선택에는 리플렉션 방식과 같은 규칙이 적용됩니다.
- 컴포넌트가 있는 모듈마다 KSP를 적용하세요. 스캔 대상 패키지에서 생성된 Vaxel 정의를 찾으면 클래스패스 스캔을 생략합니다.
- KSP가 생성자나 핸들러를 직접 호출하는 코드를 만들 수 없으면 빌드 로그에 이유를 남깁니다. 해당 Vaxel이나 핸들러에는 리플렉션을 사용합니다.
  - Vaxel 생성자가 `private`이거나 파라미터에 기본값이나 `vararg`가 있으면 리플렉션으로 Vaxel을 생성합니다. 주 생성자 없이 생성자가 여러 개인 클래스도 마찬가지입니다.
  - 생성자나 `@Vaxel` 팩토리 메서드에 `Store<String>` 또는 `List<Store<String>>` 같은 의존성을 주입하면 해당 컴포넌트는 리플렉션으로 등록합니다. 타입 인자를 제외한 타입이 같은 후보 중 하나를 선택하려면 `@Qualifier`를 사용하세요.
  - 핸들러가 `private`이거나 타입 변수 또는 `vararg`를 쓰면 리플렉션으로 호출합니다. 기본값이 있는 파라미터가 4개 이상일 때도 마찬가지입니다.

## vaxcer.di.mode

| 값 | 동작 |
|---|---|
| `auto` (기본) | 생성 정의가 있으면 쓰고, 없으면 스캔 |
| `generated` | 생성 정의만. 없으면 시작 실패 |
| `reflection` | 클래스패스를 스캔하고 리플렉션으로 Vaxel을 등록합니다. 생성 코드 사용 여부에 따른 동작 차이를 확인할 때 쓸 수 있습니다 |

## 옵션

생성 클래스의 기본 이름에는 패키지 이름과 해시가 들어갑니다. 모듈 식별자를 직접 지정하려면 `vaxcer.module` 옵션을 사용하세요.

```kotlin
ksp { arg("vaxcer.module", "orders") }
```
