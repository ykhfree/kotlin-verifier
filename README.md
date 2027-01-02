# kotlin-verifier

AI가 생성한 Kotlin/JVM 코드가 우리의 명세대로 작성되었는지 **증명**하는 도구다. 테스트가 아니라 모든 경우를 다루는 증명이다.

Microsoft Research의 PDD Kit("의도 → 형식 명세 → 코드가 명세를 만족함을 증명")와 같은 일을 Kotlin/JVM에서 한다.
대상은 AI가 쓴 코드와 사람이 쓴 기존 코드 모두다. 동시성이 있는 코드를 다룬다.

## 동작 방식

```
Kotlin 소스 (수정 없음) ─┐
                          ├─> K2 컴파일러 플러그인 (FIR) ─> KVIR ─> Viper 프로그램 ─> Silicon (Z3) ─> 보고서
sidecar 명세 (.kv) ───────┘                                                                       (성질마다 PROVEN / FAILED)
```

1. 사람이 명세를 sidecar 파일(`.kv`)에 쓴다. 각 절에는 원문 근거(`source`)와 서명(`reviewed ... sha256`)이 붙는다.
2. 도구가 Kotlin 소스를 K2 FIR로 읽고, sidecar의 이름을 코드의 심볼에 묶는다 (`kv resolve`).
3. 도구가 코드를 중간 표현 KVIR로 낮추고, 지원하지 않는 구문을 거부한다 (`kv lower`).
4. 도구가 Viper 프로그램을 만들고 Silicon으로 증명한다 (`kv emit`, `kv verify`).
5. 보고서는 성질마다 PROVEN 또는 FAILED를 낸다. 서명된 절이나 신뢰한 함수 본문이 바뀌면 `stale-review` 오류가 난다.

## 지원하는 코드 모양

이 도구의 목표는 로직의 모양과 관계없이 코드가 명세대로 구현되었는지 증명하는 것이다. 지금 번역기는 다음 세 가지 모양의 모듈만 읽는다. 다른 모양의 코드는 sidecar를 써도 아직 증명할 수 없다.

| 모양 | 설명 | 설계 문서 |
|---|---|---|
| L1 토큰 프로토콜 | `object`나 `companion object`의 맵 하나를 쓴다. 연산 하나가 `ConcurrentHashMap.compute` 하나이고, 획득이 토큰을 발급하고 해제가 그 토큰을 끝낸다. sidecar에 ghost record(set-once 필드 하나, ends 필드 하나)와 `witness` 필드가 필요하다 | `DESIGN-v0.md` |
| aspect 캐시 | 클래스 인스턴스의 맵 하나를 쓴다. `getOrCreate`와 생성 함수로 객체를 한 번만 만든다 | `DESIGN-B.md` |
| L3 client 프로토콜 | 외부 호출의 순서와 결과를 사건 기록으로 명세한다. lock 의무와 백그라운드 과제(`CompletableFuture.runAsync`, kotlinx `launch`)도 다룬다. 둘 다 없는 순차 코드도 된다 | `DESIGN-E.md` (순차 코드: 15절) |

연산마다 `compute`가 하나여도 위 모양이 아니면 다루지 못한다. 예를 들어 토큰 없이 상태만 바꾸고 `Boolean`을 돌려주는 키별 rate limiter는 끝까지 판정되지 않는다. 이유는 다음과 같다.
- `object` 모듈은 ghost record와 `witness`를 요구한다.
- 인스턴스 모듈은 연산 결과를 담는 지역 `AtomicBoolean`을 받지 않고, 맵 값의 필드를 읽는 결과도 받지 않는다.
- 맵 값 클래스의 필드 타입은 `Long`, `AtomicBoolean`, `Semaphore`, sidecar 타입만 된다. `Int`와 `Boolean` 필드는 안 된다.

sidecar는 요구사항과 구현의 모양을 함께 담는다. 필드, 토큰 형식, 카운터가 다른 구현은 이름만 바꿔서 묶을 수 없고, sidecar의 어휘를 그 구현에 맞게 다시 써야 한다. 그래서 AI에게 코드를 맡길 때는 코드 모양을 규칙으로 함께 줘야 한다.

## 한눈에 보는 사용 과정

내 프로그램이 명세대로 동작하는지 확인하려면 아래 일곱 가지를 차례로 한다. 이 절은 무엇을 왜 하는지만 설명한다. 입력할 명령은 [처음부터 따라하기](#처음부터-따라하기)에 있다.

사람과 도구가 하는 일은 다르다. 사람은 **무엇이 맞는 동작인지** 정한다. 도구는 **코드가 정말 그렇게 동작하는지** 증명한다.

```
 [사람] 1 대상 고르기 -> 2 할 일을 글로 쓰기 -> 3 명세 파일로 옮기기
                                                       |
                                                       v
 [사람] 7 다시 확인 <- 6 결과 읽기 <- [도구] 5 증명 <- [사람] 4 읽고 서명
```

예로 드는 프로그램은 `examples/session-cache/`의 캐시다. 사용자마다 `Session`을 하나 만들어 보관한다.

1. **확인할 코드를 고른다.** 이 도구는 모든 코드를 다루지 않는다. 먼저 내 코드가 [지원하는 코드 모양](#지원하는-코드-모양)에 맞는지 본다. `kv discover`가 후보 위치를 찾아 준다. 맞는 모양이 없으면 여기서 멈춘다.

2. **프로그램이 지켜야 할 일을 평소 말로 쓴다.** 코드를 보고 쓰지 않고, 원하는 동작을 쓴다. 코드를 보고 쓰면 코드의 버그까지 명세가 된다.
   - "사용자 한 명에게 `Session`을 최대 하나 만든다."
   - "한 번 만든 `Session`은 다른 것으로 바뀌지 않는다."
   - "돌려주는 `Session`은 캐시에 보관한 바로 그 `Session`이다."

3. **그 문장을 명세 파일(`.kv`)로 옮긴다.** 명세 파일은 코드 옆에 따로 두는 파일이고, sidecar라고도 부른다. Kotlin 코드는 고치지 않는다. 명세 파일에는 두 가지를 쓴다.
   - 지켜야 할 일: 위의 세 문장은 차례로 `P_once`, `P_stable`, `P_same`이 된다.
   - 코드와의 연결: 명세의 이름이 코드의 어느 클래스, 필드, 함수인지 적는다.

   초안은 AI에게 맡겨도 된다. 초안이 2번의 문장과 같은 뜻인지는 사람이 확인한다. 명세가 이미 Markdown, Confluence, Jira에 있으면 [자연어 명세에서 sidecar 만들기](#자연어-명세에서-sidecar-만들기)를 따른다.

4. **도구가 대신 확인하지 못하는 부분을 사람이 읽고 서명한다.** 서명은 "내가 이 내용을 읽었고 맞다"는 기록이다. 서명할 곳은 두 종류다.
   - 도구가 본문을 증명하지 않고 믿는 함수(`trusted fun`). 예제에서는 `Session`을 만드는 `create`다.
   - 명세의 뜻. 명세 파일에 `review intent`를 쓰면 도구가 여기에도 서명을 요구한다.

   `kv resolve`가 서명이 빠진 곳을 알려 준다. 읽지 않고 서명하면 그 뒤의 증명도 믿을 수 없다.

5. **도구를 실행한다.** `kv lower`로 도구가 읽지 못하는 코드가 있는지 본다. 그다음 `kv verify`로 증명한다. 테스트처럼 몇 가지 입력을 넣어 보는 것이 아니라, 모델 안의 모든 경우를 따진다.

6. **결과를 읽고 다음 일을 정한다.**

   | 결과 | 쉬운 뜻 | 할 일 |
   |---|---|---|
   | `PROVEN` | 코드가 명세를 지킨다 | 보고서의 `Assumptions`를 읽는다. 도구가 확인하지 않고 믿은 것의 목록이다. 받아들일 수 있으면 끝이다 |
   | `FAILED` | 명세를 지킨다는 것을 증명하지 못했다 | 보고서가 가리키는 성질과 코드 위치를 본다. 코드의 버그, 잘못 쓴 명세, 부족한 보조 불변식(증명을 돕는 힌트) 중 무엇인지 가려서 고친다 |
   | `INCOMPLETE` | 도구가 끝까지 판정하지 못했다 | 통과가 아니다. 보고서가 알려 주는 원인을 고친다. [알려진 한계](#알려진-한계)도 본다 |
   | `ERROR` | 증명을 제대로 하지 못했다 | 오류 메시지를 [막힐 때](#막힐-때)의 표에서 찾는다 |

   처음 `PROVEN`이 나오면 코드에 일부러 버그를 넣고 다시 실행한다. `FAILED`가 나와야 명세가 그 버그를 잡는 것이다. 여전히 `PROVEN`이면 명세에 빠진 내용이 있는지 본다. 확인한 뒤 코드를 되돌린다.

7. **바뀌면 다시 확인한다.** 코드가 바뀌면 5번부터 다시 한다. 지켜야 할 일이 바뀌면 2번부터 다시 한다. 서명한 내용이 바뀌었으면 도구가 `stale-review` 오류를 낸다. 그러면 사람이 바뀐 내용을 읽고 다시 서명한다.

`PROVEN`은 "이 프로그램에 버그가 없다"는 뜻이 아니다. "명세에 쓴 내용을, `Assumptions`가 맞다는 조건에서 지킨다"는 뜻이다. 명세에 쓰지 않은 동작은 확인하지 않는다.

## 처음부터 따라하기

이 절은 처음 쓰는 사람을 위한 순서다. 1-4단계는 저장소에 든 예제로 도구를 익힌다. 5단계에서 내 코드에 적용한다.

예제는 `examples/session-cache/`에 있다. 사용자마다 `Session`을 하나만 만드는 캐시다. 이 예제는 위 표의 "aspect 캐시" 모양이다.

### 1단계. 준비물 설치 (한 번만)

1. JDK 21이 있는지 확인한다. `java -version`이 21을 출력해야 한다.

   ```bash
   java -version
   ```

   - JDK 17과 25에서도 예제가 PROVEN이다. 25에서는 JVM 경고가 나온다.
   - 빌드한 JDK보다 낮은 JDK로 `kv`를 실행하지 않는다. 21로 빌드한 `kv`는 17에서 실행되지 않는다.

2. Viper(증명기 Silicon과 Z3)를 받는다. 아래 명령은 Apple Silicon Mac용 파일을 받는다.

   ```bash
   mkdir -p ~/.local/opt/viper/v.26.08-release
   cd ~/.local/opt/viper/v.26.08-release
   curl -L -o ViperToolsMacARM.zip https://github.com/viperproject/viper-ide/releases/download/v.26.08-release/ViperToolsMacARM.zip
   unzip -q ViperToolsMacARM.zip -d tools
   ```

   - 압축을 풀면 `tools/` 아래에 `backends/`, `z3/` 등이 생긴다. 도구는 이 `tools` 디렉터리를 기본값으로 쓴다.
   - 다른 OS를 쓰면 [릴리스 페이지](https://github.com/viperproject/viper-ide/releases/tag/v.26.08-release)에서 맞는 zip을 고른다. Apple Silicon Mac 외의 OS에서는 확인하지 않았다.
   - 다른 위치에 풀었으면 그 `tools` 경로를 환경 변수 `VIPER_HOME`이나 옵션 `--viper-home`으로 준다.

3. 저장소 최상위 폴더로 가서 `kv` CLI를 만든다.

   ```bash
   cd translator
   ./gradlew installDist
   cd ..
   ```

4. 이후 명령을 짧게 쓰려고 변수 두 개를 정한다. 저장소 최상위 폴더에서 실행한다.

   ```bash
   KV=$PWD/translator/build/install/kv/bin/kv
   CP=$PWD/translator/build/install/kv/lib/kotlin-stdlib-2.4.21.jar
   ```

   - `KV`는 도구 실행 파일이다.
   - `CP`는 대상 코드를 컴파일할 때 쓰는 jar 목록(classpath)이다. 예제는 Kotlin 표준 라이브러리만 쓰므로 jar 하나면 된다.
   - 새 터미널을 열면 이 변수가 없어진다. 그러면 4번을 다시 실행한다.

### 2단계. 예제로 첫 증명 (PROVEN)

1. 예제 폴더로 간다.

   ```bash
   cd examples/session-cache
   ```

2. 증명을 실행한다.

   ```bash
   $KV verify --root . --classpath $CP session-cache.kv
   ```

3. 첫 줄이 `module: PROVEN`이면 성공이다. exit code는 0이다.

   ```
   example.SessionCache (session-cache.kv)    module: PROVEN (Silicon 2.23 s)
     action getOrCreate  SessionCache.kt:12:9   PROVEN
     init PROVEN
   ```

   - `--root .`: sidecar의 `source` 경로가 이 폴더 기준이라는 뜻이다.
   - `session-cache.kv`: 명세 파일(sidecar)이다. 코드는 바꾸지 않고, 명세를 이 파일에 따로 쓴다.
   - 결과 뒤의 `Assumptions` 줄은 Silicon이 확인하지 않은 가정이다. 사람이 읽고 받아들일지 정한다.

예제의 두 파일:

| 파일 | 내용 |
|---|---|
| `src/example/SessionCache.kt` | 검증 대상 코드. `getOrCreate`가 `computeIfAbsent`로 사용자마다 `Session`을 하나 만든다 |
| `session-cache.kv` | 명세. 줄마다 주석으로 뜻을 적었다 |

`session-cache.kv`의 각 줄이 하는 일:

| 줄 | 뜻 |
|---|---|
| `module example.SessionCache` | 검증할 클래스. 인스턴스 하나가 모듈 하나다 |
| `source "src"` | 검사할 소스. `--root` 기준 경로다. 폴더를 주면 그 아래의 모든 `.kt` 파일을 컴파일한다 |
| `type UserKey = opaque` | 맵의 key 타입(`String`). 도구는 key를 `==`로만 비교한다 |
| `state m: Map<UserKey, Sess> = sessions` | Kotlin 필드 `sessions`를 명세에서 `m`이라고 부른다 |
| `set-once P_stable: m` | 성질: 한 번 들어간 값은 바뀌지 않는다 |
| `class Sess = Session { }` | 맵 값의 클래스. 필드는 모델링하지 않는다 |
| `use jdk.ConcurrentHashMap...` | 도구가 내장 모델로 믿는 JDK 호출 |
| `trusted fun SessionCache.create(...)` | 도구가 본문을 번역하지 않는 함수. 사람이 읽고 계약을 쓴다 |
| `returns fresh Sess` / `throws` / `effects none` | 계약: 정상 반환은 새 객체다 / 예외를 던질 수 있다 / 맵을 바꾸지 않는다 |
| `reviewed "..." sha256 "..."` | 서명: 사람이 이 함수 본문을 읽었다. `sha256`은 그때의 함수 지문이다 |
| `operation getOrCreate = fun SessionCache.getOrCreate` | 증명할 Kotlin 함수. 맵 action을 정확히 하나 가져야 한다 |
| `free thrown = call create` | `thrown`: `create`가 예외를 던졌는지 나타내는 값 |
| `ensures P_same: ...` | 성질: 예외가 없으면(`!exc`) 반환값(`res`)이 맵이 key `k`에 가진 값이다 |
| `invariant P_once: ...` | 성질: 사용자 한 명에게 `Session`을 최대 하나 만든다 |
| `hole MI_INV """..."""` | 증명을 돕는 보조 불변식. 이것이 없으면 Silicon이 `P_once`를 증명하지 못한다 |

명세 식에 나오는 이름:

| 이름 | 뜻 |
|---|---|
| `S` | 모듈 객체 (`SessionCache` 인스턴스). `S.m`은 위의 `state m`이다 |
| `k` | 이 호출의 맵 key (`getOrCreate`의 `user`) |
| `has(S, k)` | 맵에 key `k`가 있다 |
| `res`, `exc` | 반환값, 호출이 예외로 끝났는지 |
| `S.created` | `create`가 돌려준 모든 객체 (도구가 기록한다) |
| `qr.gFor` | 객체 `qr`을 만든 호출의 key (도구가 기록한다) |

### 3단계. 버그를 넣어 FAILED 보기

1. `src/example/SessionCache.kt`의 12번째 줄을 아래처럼 고친다. `compute`는 기존 `Session`이 있어도 새 것으로 바꾼다. 그래서 같은 사용자가 두 번 부르면 `Session`이 바뀐다.

   ```kotlin
   // 고치기 전
           sessions.computeIfAbsent(user) { create(user) }
   // 고친 뒤
           sessions.compute(user) { _, _ -> create(user) }!!
   ```

2. 다시 증명한다.

   ```bash
   $KV verify --root . --classpath $CP session-cache.kv
   ```

3. 결과가 `FAILED`다. exit code는 1이다. 어느 성질이 깨졌는지 보고서가 알려 준다.

   ```
   example.SessionCache (session-cache.kv)    module: FAILED (Silicon 2.24 s)
     action getOrCreate  SessionCache.kt:12:9   FAILED (property)
         Postcondition of getOrCreate might not hold: sidecar P_stable session-cache.kv:15:1 (incomplete quantifiers)
   ```

   `P_stable`("한 번 들어간 값은 바뀌지 않는다")이 깨졌다. 이 버그를 정확히 가리킨다.

4. 12번째 줄을 원래대로 되돌린다.

### 4단계. 신뢰 함수를 바꿔 `stale-review` 보기

`trusted fun`의 본문은 도구가 증명하지 않는다. 사람이 읽고 서명한다. 서명 뒤에 본문이 바뀌면 도구가 증명을 멈춘다.

1. `create`의 메시지를 `"empty user"`에서 `"user is empty"`로 바꾼다.
2. 다시 증명한다.

   ```bash
   $KV verify --root . --classpath $CP session-cache.kv
   ```

3. 결과가 `stale-review` 오류다. exit code는 4다.

   ```
   session-cache.kv:33:3: error[stale-review]: trusted fun create changed after its review: the note records sha256 "23e5491275ddb376", the declaration at SessionCache.kt:14 now has sha256 "8de084870bc1370f"; a person must review it again
   ```

4. 바뀐 본문을 읽는다. 계약(`returns fresh`, `throws`, `effects none`)이 여전히 맞는지 확인한다.
5. 맞으면 `session-cache.kv`의 `sha256 "23e5491275ddb376"`을 메시지의 새 값 `sha256 "8de084870bc1370f"`로 바꾼다. 이것이 다시 서명하는 일이다.
6. 다시 증명하면 PROVEN이다.
7. 메시지와 `sha256`을 원래대로 되돌린다.

### 5단계. 내 코드에 적용하기

1. 내 코드가 위 "지원하는 코드 모양" 표의 세 모양 중 하나인지 확인한다. 아니면 sidecar를 써도 증명할 수 없다.
2. 대상 프로젝트를 빌드한다. 다른 모듈에 의존하면 그 모듈의 class 파일이 있어야 컴파일된다.

   ```bash
   ./gradlew classes
   ```

3. 대상 프로젝트의 classpath를 얻는다. Gradle 프로젝트이면 저장소의 `translator/scripts/kv-classpath.gradle`을 쓴다. `:MODULE`은 대상 코드가 든 모듈 이름이다. 모듈이 하나뿐인 프로젝트이면 `:MODULE:`을 빼고 `kvClasspath`만 쓴다.

   ```bash
   ./gradlew -q -I /path/to/kotlin-verifier/translator/scripts/kv-classpath.gradle :MODULE:kvClasspath > /tmp/cp.txt
   CP=$(cat /tmp/cp.txt)
   ```

   - 모듈에 `.java` 파일이 있으면 스크립트가 그 class 폴더(`build/classes/java/main`)도 출력한다. `kv`는 `.kt` 파일만 컴파일하기 때문이다. 그래서 2번의 `./gradlew classes`를 먼저 실행해야 한다.
   - Maven 프로젝트에서는 확인하지 않았다. `CP`는 대상 코드가 컴파일에 쓰는 jar와 class 폴더를 `:`로 이은 값이다. Kotlin 표준 라이브러리가 꼭 들어 있어야 한다.

4. 후보를 찾는다. 도구가 `ConcurrentHashMap` 호출마다 파일 위치, 클래스, 함수를 한 줄씩 출력한다.

   ```bash
   $KV discover --classpath "$CP" src/main/kotlin
   ```

   - 예제에서는 `.../SessionCache.kt:12:9 sessions.computeIfAbsent class=example.SessionCache fun=getOrCreate lambda=12:40`이 나온다.
   - client 모양이면 `--client`를 붙인다. 이 명령은 백그라운드 과제가 있는 클래스만 찾는다. 과제가 없는 코드는 대상 함수를 직접 고른다.

5. sidecar를 쓴다.
   - aspect 캐시 모양이면 `examples/session-cache/session-cache.kv`를 복사해서 이름을 바꾼다. 바꿀 곳은 `module`, `source`, `state`의 필드 이름, `class`, `trusted fun`, `operation`이다.
   - `source`에는 대상 코드가 참조하는 같은 모듈의 파일이 모두 들어가야 한다. 그래서 보통 `src/main/kotlin` 같은 폴더를 준다. 파일 하나만 주면 다른 파일의 클래스를 찾지 못해 컴파일이 실패한다.
   - L1 토큰 프로토콜과 L3 client 프로토콜은 이름만 바꿔서는 안 된다. 상태, 토큰 형식, 성질을 그 구현에 맞게 다시 써야 한다. 참고할 sidecar는 `specs/reqshield/keylocallock.core.kv`(L1, `keylocallock.common.kv`를 include한다)와 `specs/reqshield/reqshield.core.kv`(L3)다. 문법은 `DESIGN-v0.md`(L1)와 `DESIGN-E.md`(L3)에 있다. 이 두 모양의 따라하기는 아직 없다.
   - `review intent`가 없으면 `ensures`와 `invariant`는 서명 없이도 통과한다. 이 절을 `true`로 약하게 고쳐도 PROVEN이다. 보고서의 `Unsigned clauses` 줄이 서명 없는 절을 싣는다. 예제의 sidecar도 이 경우다.
   - `review intent` 줄 자체는 서명이 덮지 않는다. 이 줄을 지우면 이 줄이 요구하는 검사가 모두 꺼진다. 그래서 이 줄이 남아 있는지 사람이 본다.
   - 연산마다 key 절을 쓴다 (예: `key k = param user`). key 절은 코드가 맵에 써야 할 key를 정한다. `review intent` 아래에서는 필수다. 없으면 틀린 key를 쓰는 코드도 PROVEN이고, 보고서의 `Key not specified` 줄이 그 연산을 싣는다. 예제의 sidecar도 이 경우다. 문법은 `DESIGN-v0.md` 4.2 "key 절"에 있다.
   - key에 인스턴스 필드가 들어가면(예: req-shield의 `keyScope`) 그 필드를 `key part this.P prefix-free`로 선언하고, key 절에 원자 `this.P`로 적는다 (예: `key k = call lockKey(this.keyScope, key, lockType)`). key 함수가 본문에서 그 필드를 읽으면 `trusted fun ... reads this.P = key`로 적는다. 규칙은 `DESIGN-v0.md` 4.2 "key 부분"에 있다.
   - `hole`과 `invariant`의 trigger(`{ ... }`)에는 `has(S, x)`를 쓰지 않는다. 대신 `S.m[x]`를 쓴다.
   - 참고 sidecar는 `review intent` 아래에 있다. 그래서 의도 절마다 `source` 줄과 서명(`reviewed`)이 필요하다. 서명하기 전에는 `kv resolve`, `kv lower`, `kv verify`에 `--draft`를 붙이면 서명 없는 의도 절이 오류가 아니다. 이때 `kv verify`의 PROVEN은 exit code가 0이 아니라 5다.
6. `trusted fun`의 `reviewed` 줄에서 `sha256 "..."`을 뺀 채로 이름을 묶는다.

   ```bash
   $KV resolve --root . --classpath "$CP" my-module.kv
   ```

   - `--root`는 sidecar의 `source` 경로가 기준으로 삼는 폴더다. 보통 대상 프로젝트의 최상위 폴더다.
   - 도구가 `missing-fingerprint` 오류와 함께 넣을 값을 알려 준다: `write sha256 "..." ... after it once a person has read it`.
   - 그 함수 본문을 읽는다. 계약이 맞으면 메시지의 `sha256 "..."`을 `reviewed "..."` 뒤에 붙인다.
7. `kv resolve`가 오류 없이 끝날 때까지 6번을 되풀이한다. 성공하면 sidecar 이름마다 묶인 Kotlin 위치가 나온다.
8. 지원하지 않는 구문이 있는지 확인한다. 마지막 줄이 `W1-W16: 0 violation(s)`이면 된다.

   ```bash
   $KV lower --root . --classpath "$CP" my-module.kv
   ```

9. 증명한다.

   ```bash
   $KV verify --root . --classpath "$CP" my-module.kv
   ```

10. 결과를 아래 "판정 읽기"에 따라 읽는다.

### 막힐 때

| 증상 | 원인 | 할 일 |
|---|---|---|
| `kv: compilation failed` (exit 4) | 대상 코드가 컴파일되지 않는다 | `CP`에 필요한 jar가 모두 있는지 본다. 대상 프로젝트를 먼저 빌드한다. `source`가 파일 하나이면 폴더로 바꾼다 (5단계 5번). 프로젝트가 특별한 컴파일러 옵션을 쓰면 `--kotlinc "옵션"`으로 준다 |
| `kv: compilation failed`이고 대상 코드가 컴파일러 플러그인(예: `kotlinx.serialization`)을 쓴다 | `kv`는 프로젝트의 플러그인을 자동으로 싣지 않는다 | `--kotlinc "-Xplugin=플러그인.jar"`를 준다. jar는 대상 프로젝트의 Kotlin 버전이 아니라 `kv`의 Kotlin 버전(2.4.21)용이어야 한다. 맵 필드가 `private`이면 다른 방법도 있다. `source`에 그 파일 하나만 주고, 프로젝트의 class 폴더를 `CP`에 넣는다 |
| `INCOMPLETE`이고 보고서가 `.java` 파일을 `not audited`로 싣는다 | 맵 필드가 `internal`이면 같은 모듈의 Java 코드도 맵을 바꿀 수 있다. 도구는 Java 파일을 읽지 못한다 | 맵 필드를 `private`으로 바꾼다 |
| `kv: Silicon is not installed` (exit 4) | Viper 경로가 틀렸다 | 1단계 2번을 확인한다. 다른 곳에 풀었으면 `VIPER_HOME`을 그 `tools` 폴더로 정한다 |
| `error[unknown-key-class]` 또는 `error[kotlin-type]: state m needs a ConcurrentHashMap<String, ...>` | key 타입이 맞지 않는다. `opaque`는 `String` key, `opaque java.lang.reflect.Method`는 `Method` key만 받는다 | key가 `String`이면 `type X = opaque`, `Method`이면 `type X = opaque java.lang.reflect.Method`로 쓴다. 그 밖의 key 타입(예: `Long`)은 지원하지 않는다 |
| `error[missing-fingerprint]` | `trusted fun`에 서명이 없다 | 본문을 읽고 메시지의 `sha256` 값을 `reviewed` 뒤에 붙인다 (5단계 6번) |
| `error[missing-key]` | `review intent` 아래의 연산에 key 절이 없다 | `key k = param NAME`, `key k = call FN(ARG, ...)`, `key k = local` 중 하나를 쓴다 (5단계 5번) |
| `error[key-mismatch]` | 코드가 맵에 쓰는 key가 key 절과 다르다 | 코드가 틀렸으면 코드를 고친다. 명세가 틀렸으면 key 절을 고치고 다시 서명한다 |
| `error[key-reads]` | key 함수 본문이 `this`에서 읽는 프로퍼티가 `reads`와 다르다 | 코드가 틀렸으면 코드를 고친다. 명세가 틀렸으면 `reads`를 고치고 다시 서명한다 |
| `error[key-part]` | key 부분이 `private` 프로퍼티가 아니거나, 생성자와 `init` 블록 밖에서 쓰인다. 또는 `this.P`나 `reads`가 선언되지 않은 key 부분을 가리킨다 | 메시지의 위치를 본다. 필드를 생성자에서만 정하게 고치거나 `key part` 선언을 더한다 |
| `warning[key-part-empty]` | key 부분의 초기화식이 `""`이고 생성자가 다른 값을 쓴다. `""`는 모든 값의 접두사다 | 모든 객체가 같은 모양의 비지 않은 값(예: `"name:"`)을 갖게 고친다. 서명하는 사람은 값의 집합이 접두사 자유인지 본다 |
| `error[unique-closure]` | 생성 함수(`= unique`)나 함께 서명한 선언이, `private`이 아니면서 상태를 가질 수 있는 최상위 선언(함수와 `const val`을 뺀 모든 선언)을 부른다. 서명 밖의 코드가 그 상태를 바꿀 수 있다. 또는 생성 함수가 클래스나 객체의 멤버다 | 그 선언을 `private`으로 바꾸거나 부르지 않게 고친다. 멤버인 생성 함수는 최상위 함수로 옮긴다 |
| `error[stale-review]` | 서명 뒤에 함수나 명세 절이 바뀌었다 | 다시 읽고 메시지의 새 `sha256` 값으로 바꾼다 (4단계) |
| 코드가 맞는데 `FAILED` | 보조 불변식(`hole MI_INV`)이 약할 수 있다 | 예제에서 `hole`을 `true`로 바꾸면 맞는 코드도 `P_once`가 FAILED다. 불변식을 보강한다. FAILED가 항상 코드 버그는 아니다 |
| `INCOMPLETE` 또는 `UNSUPPORTED` | 도구가 번역하지 못하는 구문이 있다 | `kv lower`로 위치를 찾는다. 아래 "알려진 한계"를 본다 |
| `INCOMPLETE`와 `Contradictory preconditions ... not checked` | 전제가 서로 모순인지 검사하는 실행이 답을 내지 못했다 (시간 초과 등) | `--assert-timeout`이나 `--wall-seconds`를 늘려 다시 실행한다 |

### 명령 요약

`kv`를 인자 없이 실행하면 전체 사용법이 나온다.

```
kv discover | resolve | lower | emit | verify        # 소스 → 증명의 각 단계
kv mutation-sites                                    # 변이를 넣을 위치
kv hole skeleton | check                             # LLM이 채우는 불변식 hole
kv spec snapshot | stale | restamp | check | cells   # 자연어 명세 → sidecar 흐름 (DESIGN-C)
```

## 판정 읽기

`kv verify`의 exit code: 0 PROVEN, 1 FAILED, 2 사용법 오류, 3 INCOMPLETE (미지원 구문, 또는 모순된 전제 검사에 답이 없음), 4 ERROR (컴파일 오류, sidecar 오류, 규칙 위반, Silicon 없음, Silicon 비정상 실행, action의 전제가 서로 모순), 5 `--draft`로 PROVEN (서명 전이므로 성공이 아니다).

판정 규칙 (`DESIGN-v0.md` 5.8):

| 대상 | 판정 |
|---|---|
| action | PROVEN: 그 메서드에 오류 없음. FAILED: 오류 1개 이상. UNSUPPORTED: 지원하지 않는 구문이 있어 출력하지 않음. ERROR: 실행 비정상, 또는 전제(MI와 신뢰 계약)가 서로 모순이어서 증명이 공허함 |
| 모듈 | PROVEN: 모든 action, init, lemma, probe가 PROVEN. FAILED: 하나라도 FAILED. INCOMPLETE: FAILED는 없고, UNSUPPORTED가 있거나 모순된 전제 검사가 시간 초과 등으로 답을 내지 못함. ERROR: 실행 비정상, 또는 FAILED는 없고 전제가 모순인 action이 있음 |

INCOMPLETE는 "일부만 증명됨"이 아니다. 모델링하지 않은 action이 불변식을 깰 수 있다. 그래서 다른 action의 증명은 "모델링한 action만 있을 때"의 증명이다.

PROVEN은 모델 위의 증명이다. Silicon이 확인하지 않는 가정이 있다 (전체 목록은 `DESIGN-v0.md` 부록 B). 보고서의 `Assumptions` 줄이 해당 모듈의 가정을 싣는다. `Tools` 줄은 kv, Kotlin 컴파일러, Silicon, Z3, JDK의 버전을 싣고, `Compile classpath` 줄은 컴파일에 쓴 jar 이름을 싣는다. 아래는 주요 가정이다.
1. `ConcurrentHashMap.compute`는 key마다 원자적이고, 함수를 정확히 한 번 부른다.
2. `Long`은 무한 정수다. 지점마다 진단만 낸다.
3. action 밖에서 읽은 값(시계, 경쟁 읽기, 인스턴스 값)은 임의 값이다.
4. `trusted fun`의 계약은 사람이 본문을 읽고 확인했다.
5. 로그와 거부 카운터는 모델 상태에 영향이 없다.
6. 다른 key의 action은 원자적 카운터만 공유한다. 그래서 key 하나씩 증명한다.
7. 토큰 템플릿(`"local-" + n`)은 카운터 값이 다르면 다른 문자열을 만든다.
   생성 함수(`trusted fun ... = unique T`)는 매번 null이 아닌 새 문자열을 반환하고, 모델이 읽는 상태를 바꾸지 않는다. 사람이 본문과, 같은 파일에서 본문이 부르거나 본문의 `private` 상태를 쓰는 최상위 선언을 읽고 확인했다.
8. `Error`(예: `OutOfMemoryError`)는 치명적이다. 그 뒤에 실행되는 action은 없다.
9. key 함수(`trusted fun ... = key`)의 결과는 인자와 `reads`의 key 부분에만 달려 있고, 명세가 원할 때만 두 입력이 같은 key를 갖는다. 사람이 본문을 읽고 확인했다. key 부분(`key part this.P prefix-free`)의 값은 접두사 자유 집합이다. 사람이 생성자를 읽고 확인했다. 생성자를 부르는 코드는 확인하지 않는다.
10. 신뢰 모델은 JDK 21과 모델 출처에 적힌 라이브러리 버전의 동작이다. 프로그램을 실행하는 버전과 같은지는 확인하지 않는다.
11. fast path(`use jdk.ConcurrentHashMap.linearizableGet`)가 있으면 두 가지를 더 가정한다. T1: `ConcurrentHashMap.get`은 호출 중 어느 시점의 값을 반환한다 (Javadoc "Retrievals reflect the results of the most recently completed update operations holding upon their onset", ConcurrentHashMap.java:87-89). T2: `@Volatile` 필드 읽기는 마지막 쓰기를 보고, `long`은 찢어지지 않는다 (JLS 17.4.4, 17.7). fast path의 조기 반환을 action의 조기 반환으로 보는 논증도 Silicon이 확인하지 않는다 (`DESIGN-v0.md` 2.15).

상태 필드가 `private`이면 도구는 모듈 파일만 감사한다. `internal`이면 같은 소스 세트(`src/main` 등)의 모든 파일을 감사해야 한다. `source`에서 빠진 `.kt` 파일이나 `.java` 파일이 있으면 판정은 INCOMPLETE다. 보고서의 `Audited files` 줄이 감사한 파일과 도구가 찾아본 폴더를 싣는다.

### 서명이 보장하는 것과 보장하지 않는 것

서명(`reviewed "<메모>" sha256 "<지문>"`)은 글이 검토 뒤에 바뀌었는지만 알려 준다. 누가 서명했는지는 확인하지 못한다. 지문은 누구나 계산할 수 있다. AI agent도 마찬가지다.

서명이 덮는 글은 의도 절(key 절, 발급 규칙, `ensures`, 허용 절, `invariant`, `lemma`, probe 등), 어휘(`type`, `class` 등), `scope`, `exclude`, `trusted` 선언이다. 이름을 묶는 줄(`module`, `source`, `state`, `use`, `operation`의 대상 함수, `free`)은 덮지 않는다. 이 줄을 고치면 다른 필드나 함수를 증명할 수 있지만 `stale-review`는 나지 않는다. 사람이 diff로 확인해야 한다. 예외가 하나 있다. 서명한 key 절은 그 `operation`의 대상 함수도 덮는다.

1. 서명된 글을 고치면 `stale-review` 오류가 난다.
2. `kv spec restamp`는 그 글의 메모를 지운다. 이전 검토자는 새 글을 읽지 않았기 때문이다. `review intent`가 있으면 그 절은 `unreviewed` 오류가 된다. `review intent`가 없으면 발급 규칙과 허용 절만 오류다. 나머지 절은 통과하고, 보고서의 `Unsigned clauses` 줄에 나온다.
3. 사람이 새 글을 읽고 `reviewed "<이름 날짜: 뜻>"`을 쓴다. 다시 `kv spec restamp`를 실행하면 지문이 붙는다.
4. 사람의 승인은 저장소에서 강제한다. 예: GitHub의 CODEOWNERS에 `*.kv`를 넣고, 보호된 브랜치에서 code owner의 승인을 요구한다.

## 자연어 명세에서 sidecar 만들기

명세가 Markdown, Confluence 페이지, Jira 이슈에 있을 때 쓴다 (`DESIGN-C.md`, `DESIGN-J.md`).

1. 원문을 블록으로 나눈다: `kv spec snapshot --out SNAP NAME=FILE...`. 블록마다 앵커와 지문이 붙는다.
2. sidecar의 의도 절마다 원문을 인용한다: `source "<anchor>" quote "<인용>"`.
3. 원문이 바뀌었는지 확인한다: `kv spec stale --snapshot SNAP SIDECAR.kv`. 인용이 원문 어디에도 없으면 `stale-source` 오류다.
4. 사람에게 보이기 전에 검사한다: `kv spec check`.

명세에 새 문단이 생겼을 때 빠뜨리지 않으려면, sidecar에 범위를 적는다 (`DESIGN-C.md` 10.10):

```
scope "conf:123456"                                              // 이 페이지 전체를 책임진다
exclude "conf:123456#배경/1" because "정보용 설명" sha256 "..."   // 일부러 담지 않는 블록과 그 이유
```

`kv spec stale`은 범위 안의 블록을 어느 절도 인용하지 않고 제외 목록에도 없으면 `uncovered-block` 오류를 낸다. `review intent` 아래에서는 `scope`와 `exclude`에도 서명(`reviewed`)이 필요하다.

Confluence Cloud 페이지를 명세로 쓰는 방법 (`DESIGN-C.md` 10.8):

1. API 토큰을 Keychain에 한 번 저장한다. 토큰은 프롬프트에서 입력한다 (명령줄에 쓰지 않는다): `security add-generic-password -s SERVICE -a EMAIL -w`
2. 페이지를 받는다: `python3 -I translator/scripts/confluence_fetch.py --site https://SITE.atlassian.net --email EMAIL --keychain-service SERVICE --out DIR PAGE_ID...`
3. 스냅숏을 만든다: `kv spec snapshot --out SNAP conf:PAGE_ID=DIR/PAGE_ID.xhtml`. 비밀 모양의 문자열이 든 블록은 가려진다. 한국어 이름(`비밀번호: ...`, `토큰 = ...`)도 잡는다. 단, `비밀번호는 ...`처럼 조사 뒤의 값은 ASCII 글자와 숫자를 모두 담을 때만 가린다 (`DESIGN-C.md` 10.13). 붙여 넣은 로그와 명령의 모양(`curl -u`, `Authorization`, `Bearer`, `Cookie`, `DB_PASSWORD=`, 주소 안의 자격 증명)도 가린다. 이메일과 휴대폰 번호 모양은 어느 입력에서든 `[email]`, `[phone]`으로 바뀐다 (`DESIGN-J.md` 6.1, 8.2). 이 규칙은 이미 서명한 sidecar에도 영향이 있다. 인용한 블록이 새로 가려지거나 바뀌면, 다음 `kv spec stale`이 그 출처 줄을 오류나 경고로 낸다. 사람이 블록을 다시 읽고 서명한다.
4. 받은 폴더(DIR)는 원문 그대로라서 커밋하지 않는다.

Jira Cloud 이슈를 명세로 쓰는 방법 (`DESIGN-J.md`). 이슈는 자유 양식이어도 된다. 제목, 양식, 정해진 필드가 없어도 된다.

1. API 토큰을 Keychain에 한 번 저장한다 (위의 Confluence 1번과 같다).
2. 이슈를 받는다: `python3 -I translator/scripts/jira_fetch.py --site https://SITE.atlassian.net --email EMAIL --keychain-service SERVICE --out DIR ISSUE...`. `ISSUE`는 키(`KV-7`)나 숫자 id다. 스크립트가 다음 단계의 입력을 출력한다.
3. 스냅숏을 만든다: `kv spec snapshot --out SNAP jira:ID=DIR/ID.jira.json`. 원본 이름은 키가 아니라 이슈 id다. 그래서 이슈를 옮겨도 anchor가 그대로다.
4. 스냅숏의 경고를 읽는다. 경고에는 이슈의 글이 없고 anchor만 있다.
5. sidecar에 `scope "jira:ID"`를 적는다. 그러면 새 문단과 새 댓글이 `uncovered-block` 오류로 드러난다. 인용하지 않는 블록은 이유를 적어 `exclude`한다.
6. 받은 폴더(DIR)는 원문 그대로라서 커밋하지 않는다.

**실제 이슈로 확인(`DESIGN-J.md` 9.6의 A1-A8)을 마치기 전에는 Jira anchor가 든 sidecar를 서명하지 않는다.** 블록 글자 규칙이 곧 anchor 규칙이기 때문이다. 서명 뒤에 규칙을 바꾸면 그 블록을 모두 다시 서명해야 한다.

무엇이 스냅숏에 들어가는가:

| 항목 | 결과 |
|---|---|
| 요약, ADF 값인 모든 필드(본문, 환경, 사용자 필드), `textfield`와 `textarea` 필드 | 블록 |
| 댓글 | 블록. 필드 뒤에 오래된 순서로 둔다. 어느 글이 이기는지는 도구가 정하지 않는다 |
| 첨부, 이미지, 스마트 카드, 상위 이슈, 하위 이슈, 이슈 링크, 원격 링크 | `[not read: ...]` 블록과 경고. 내용은 읽지 않는다 |
| `visibility`가 있는 댓글, `jsdPublic`이 false인 댓글 | `[not read: restricted comment ID]` 블록과 경고. 본문을 읽지 않는다 |
| 작성자, 멘션의 이름 | 들어가지 않는다. 멘션은 `@mention`이다 |
| 취소선 | `~~글자~~`로 남는다 |

anchor는 `jira:10042#description/23025083`처럼 생겼다. 뒤의 8자리는 블록 지문의 앞부분이고, 위치가 아니다. `#` 뒤의 부분은 `summary`, `description`, `customfield_N`, `comment/<id>`, `attachment`, `parent`, `subtask`, `link`, `remotelink`다.

1. 문단을 끼우거나 순서를 바꿔도 다른 블록의 anchor는 그대로다. 새 글만 `uncovered-block`이 된다. 예외가 하나 있다. 한 부분에 같은 글자의 블록이 여럿이면 두 번째부터 `-2`, `-3`이 붙는다. 같은 글자의 블록을 그 앞에 끼우면 이 번호가 밀린다.
2. 블록의 글자를 고치면 anchor가 바뀐다. 사람이 다시 읽고, 출처 줄을 고치고, 다시 서명한다. `exclude`한 블록도 같다. 그래서 뺀 문단에 나중에 붙은 요구사항이 옛 `exclude` 아래에 숨지 않는다.

## 알려진 한계

- 코드를 고치지 않고 검증하지만, 코드가 아래 모양이어야 한다. aspect 캐시에서 다음 코드는 지원하지 않는다.
  - key 타입이 `String`이나 `java.lang.reflect.Method`가 아닌 맵 (`Long`, `UUID`, `data class` 등)
  - `ConcurrentMap`이나 `MutableMap`으로 선언한 필드
  - 맵 전체를 비우는 `clear()`
  - `object`에 둔 캐시. 도구는 `object`를 토큰 프로토콜로만 증명한다. 캐시는 클래스로 둔다
  - `computeIfAbsent(k) { Session(it) }`처럼 람다에서 생성자를 바로 부르는 코드. 생성은 `trusted fun`으로 적을 함수에 둔다
  - 생성 함수가 `Session(k).also { ... }`처럼 생성자 호출이 아닌 식을 반환하는 코드
  - 여러 값으로 만든 `String` key를 쓰면서 생성 함수에 그 key가 아닌 값을 넘기는 코드 (예: `computeIfAbsent(keyOf(user, kind)) { create(user) }`). 판정이 INCOMPLETE다. 생성 함수에 그 key를 넘긴다
  - 생성자로 주입받은 함수나 인터페이스(loader)로 값을 만드는 코드
- 모듈 상태 맵(L1과 aspect 모두)은 빈 `ConcurrentHashMap`으로 초기화해야 한다. 인자가 없거나 크기 인자(`Int`, `Float`)만 있으면 빈 맵으로 읽는다 (예: `ConcurrentHashMap(64)`, `ConcurrentHashMap(16, 0.75f, 4)`). 다른 인자를 준 초기화(예: `ConcurrentHashMap(otherMap)`)는 지원하지 않는다.
- L1 토큰 프로토콜의 토큰은 두 가지만 된다. 첫째는 카운터로 만든 문자열이다(예: `"local-" + n`, `type Token = template "local-${Long}"`). 둘째는 사람이 서명한 생성 함수가 만든 문자열이다(`type Token = opaque`와 `trusted fun ...() = unique Token`). 생성 함수는 토큰 프로토콜 모듈(`object`나 companion)의 action 안에서만 부를 수 있다. action 밖이나 캐시 클래스에서 부르면 UNSUPPORTED다. 생성 함수의 서명은 그 선언, 그 선언이 이름으로 부르는 같은 파일의 `private` 최상위 선언, 그 `private` 상태를 직접 또는 `private` 함수를 거쳐 쓰는 같은 파일의 모든 최상위 선언을 덮는다. `private`이 아니면서 상태를 가질 수 있는 최상위 선언을 부르면 `unique-closure` 오류다. 생성 함수가 부르는 `private`이 아닌 함수의 본문과 다른 파일의 코드는 덮지 않는다. 사람이 확인한다.
- 위의 세 가지 모양만 다룬다. Reactor(`Mono` 사슬)로 쓴 client 프로토콜은 아직 읽지 못한다.
- L1 토큰 프로토콜의 fast path(compute 앞의 조기 반환)는 두 모양만 된다: `lockMap[k]?.let { if (c) return L }`, 그리고 `val e = lockMap[k]` 다음의 `if (e != null && c) return L`이다. 조건 c는 없어도 된다. sidecar에 `use jdk.ConcurrentHashMap.linearizableGet`이 있어야 한다. 조기 반환은 하나이고 literal을 반환한다. 읽는 필드는 하나이고, 그 필드에 쓰는 action은 각 경로에서 한 번만, entry를 유지하는 경로에서만 쓴다. 그 필드는 `@Volatile`이어야 한다. 모양이 다르면 UNSUPPORTED이고 판정은 INCOMPLETE다. 규칙은 `DESIGN-v0.md` 2.15에 있다.
- `compute` 앞의 지역 변수에서 계산한 값을 맵 값에 저장하면, 동작이 맞아도 FAILED일 수 있다. 도구가 그 계산을 번역하지 않아서 임의 값으로 보기 때문이다. `val expiresAt = now + timeout`을 `compute` 앞에 두는 코드가 그 예다. 그런 값은 `compute` 안에서 계산한다.
- `compute` 안에서 모듈 상태가 아닌 `AtomicLong`을 증가시키면 UNSUPPORTED다. 통계용 카운터는 `compute` 밖에서 증가시킨다. 도구는 그런 카운터의 정확성을 증명하지 않는다.
- 묶인 Kotlin 지역 변수의 계산식을 바꿔도(예: `val now = nowToEpochTime() + lockTimeoutMillis`) PROVEN이 그대로다. 도구가 `free` 값의 계산을 번역하지 않기 때문이다 (`DESIGN-v0.md` 2.12 규칙 1, `DESIGN-C.md` 10.16). 그래서 묶인 지역 변수의 계산식은 사람이 읽어야 한다.
- action이 다른 객체의 property(예: `LocalLockLimit.maxEntries`)를 읽으면, 그 값은 읽을 때마다 새 임의 값이고 이름이 없다. 명세 식이 그 값을 써야 하면 `free cap = read LocalLockLimit.maxEntries`로 이름을 붙인다. 이 이름은 연산의 읽기 하나에만 붙는다. 연산이 그 property를 두 번 읽으면 연산은 UNSUPPORTED이고 판정은 INCOMPLETE다. 한 번만 읽도록 코드를 고친다(예: `val cap = LocalLockLimit.maxEntries`를 `compute` 안에 둔다). 연산이 읽지 않으면 이름은 코드가 쓰지 않는 파라미터이고, `kv lower`와 `kv verify`의 보고서가 INFO로 알린다. 규칙은 `DESIGN-v0.md` 2.12 규칙 8에 있다.
- `free` 묶기는 서명이 덮지 않는다. `kv resolve`는 한 값을 두 번 묶는 것(`free-duplicate`)과, client에서 읽히지 않는 경로에 묶은 것(`free-unused`)을 잡는다 (`DESIGN-C.md` 10.16). 두 묶기를 맞바꾼 경우와 L1의 `param`·`local` 오묶기는 아직 잡지 못한다. 그런 sidecar는 FAILED나 ERROR가 된다.
- Confluence 가져오기는 공식 API 스펙에 맞춰 만들었지만, 실제 Confluence 페이지로는 아직 확인하지 않았다 (`DESIGN-C.md` 10.8의 미확인 항목).
- Jira 가져오기도 공식 API 스펙에 맞춰 만들었고, 실제 이슈로는 아직 확인하지 않았다 (`DESIGN-J.md` 11절의 미확인 항목).
- Jira 이슈에서 블록의 순서만 바꾸면 도구가 찾지 못한다. anchor와 글자가 그대로이기 때문이다.
- `scope`를 `jira:ID#description`으로 좁히면, 나중 댓글이 본문을 뒤집어도 도구가 찾지 못한다. 그래서 `scope "jira:ID"`를 쓴다.
- 손으로 친 이름, 로그의 IP, 고객 식별자는 스냅숏에 그대로 남는다. 도구는 이메일과 휴대폰 번호 모양만 바꾼다.

## 문서

| 문서 | 내용 |
|---|---|
| `DEVELOPMENT.md` | 도구 개발: 테스트 실행, Gradle 작업, 폴더 구조 |
| `DESIGN-v0.md` | KVIR, sidecar 명세, ghost 상태 (L1 모듈) |
| `DESIGN-B.md` | aspect 캐시 모듈 |
| `DESIGN-C.md` | 자연어 명세 → sidecar 흐름, 서명 규칙 |
| `DESIGN-D.md` | compute 밖의 예약 단계 |
| `DESIGN-E.md` | L3 client 프로토콜 |
| `DESIGN-J.md` | Jira 이슈를 명세 원본으로 받기 |

## 라이선스

Copyright 2026 kanghyun.yang. Apache License 2.0 (`LICENSE`, `NOTICE`).
`translator/src/test/fixtures/req-shield/`의 req-shield 파일은 req-shield의 Apache License 2.0을 따른다 (그 폴더의 `NOTICE.md`).
