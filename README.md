# 🎟️ High-Performance Ticketing System

> SENTINEL 프로젝트 이후 고동시성·분산 처리 아키텍처에 관심이 생겨, 티켓팅 도메인을 통해 **대기열, 재고 정합성, 비동기 이벤트 처리, DB-Kafka 일관성**을 학습·검증한 Architecture Demo Project입니다.

실서비스 완성품을 목표로 하기보다, 순간적으로 요청이 몰리는 환경에서 **어떤 책임을 Redis·DB·Kafka에 둘 것인지**, 그리고 **실패 경계를 어떻게 분리할 것인지**를 실험하는 데 목적을 두었습니다.

- Redis Sorted Set 기반 대기열
- Redis Lua 기반 입장 제어와 MySQL 조건부 재고 차감
- Kafka 기반 예약 확정 비동기화
- Transactional Outbox 발행과 Inbox 중복 처리 방지
- DLQ 기반 실패 격리
- API / Domain / Infra 멀티모듈 분리

---

## 🎯 What I Wanted to Learn

이 프로젝트에서는 다음 질문을 중심으로 설계했습니다.

1. 많은 사용자가 동시에 진입하면 요청을 어떻게 제어할 것인가?
2. 여러 요청이 동시에 마지막 재고를 차감하면 정합성을 어떻게 지킬 것인가?
3. API 요청과 실제 예약 확정 처리를 어떻게 분리할 것인가?
4. DB 저장은 성공했지만 Kafka 발행이 실패하는 구간을 어떻게 줄일 것인가?
5. 비동기 Consumer가 실패했을 때 예약 상태를 어떻게 추적할 것인가?
6. 기능을 서비스 단위로 즉시 분리하지 않고도 책임 경계를 명확히 나눌 수 있는가?

---

## 🏗 Architecture

```mermaid
flowchart TD
    Client -->|대기 등록| Queue[Redis ZSet]
    Queue -->|Lua 입장 승인| Admission[사용자별 입장권]
    Client -->|예약 요청| API[Booking API]
    API -->|입장권 소비| Admission
    API -->|승인 후 트랜잭션 1| DB[(MySQL PENDING + Outbox)]
    DB -->|커밋 후 HTTP 202| Client
    DB --> Relay[Outbox Relay]
    Relay -->|bookingId로 파티션 선택| Kafka
    Kafka --> Consumer
    Consumer -->|트랜잭션 2| Final[(Inbox + 재고 + 상태)]
    Final -->|커밋 후 ACK| Kafka
    Consumer -->|재시도 소진| DLQ
    DLQ -->|PENDING만 변경| Failed[FAILED]
```

### 1. 입장과 예약 접수

Redis는 공연별 대기 순서와 입장권 만료 시각을 관리합니다. Lua에서 대기자 이동과 승인 한도 계산을 함께 수행합니다. 입장권을 사용한 요청만 DB 트랜잭션을 시작합니다. Redis 재고 차감은 비교 실험용으로 남겨 두었습니다.

`POST /api/v1/bookings?userId=1`에 `{"eventId":1,"gradeId":1}`을 보내면 예약과 발행 대상 이벤트를 같은 트랜잭션에 저장합니다. 최초 접수 응답은 HTTP 202와 `PENDING`입니다. `GET /api/v1/bookings/{bookingId}`에서 최종 상태를 확인합니다.

- 선택 헤더 `Idempotency-Key`는 사용자별로 고유합니다. 영숫자, 밑줄, 하이픈을 1~64자로 사용합니다. 같은 키로 재요청할 때도 새 입장권이 필요합니다. 동일 공연·등급이면 기존 예약을 반환하고 다른 요청에 같은 키를 사용하면 409를 반환합니다.
- V8은 사용자별로 같은 공연에 활성 예약을 한 건만 허용합니다. 기존 데이터에 중복 활성 예약이나 NULL 상태가 있다면 적용 전 정리가 필요합니다.
- 이미 매진이면 409를 반환합니다. 접수 후 경쟁에서 재고를 확보하지 못한 예약은 `CANCELLED`가 됩니다.

### 2. Outbox와 Kafka

Relay가 최대 100건을 잠그고 2분 동안 처리 권한을 확보한 뒤 DB 연결을 반환합니다. Kafka 전송에는 저장된 payload를 재사용합니다. 완료 결과를 모아 별도 트랜잭션에서 개별 성공 건만 `SENT`로 바꿉니다. 실패 건은 `FAIL`로 기록하며 재시도 간격을 1초부터 최대 60초까지 늘립니다. 발행 결과 기록이 누락돼도 처리 기한이 지나면 같은 메시지를 다시 보낼 수 있습니다.

### 3. Inbox와 예약 확정

소비자는 예약 행을 잠그고 사용자·공연·등급을 확인합니다. 메시지 ID로 재전달을 식별하고, 새 메시지 ID로 같은 예약이 도착해도 예약 상태를 검사합니다. `booking_inbox` 삽입, `remain_count > 0` 조건부 차감, 예약 상태 전환은 하나의 MySQL 트랜잭션입니다. 커밋이 끝나면 Kafka 오프셋을 확인 처리합니다.

처리 실패 시 500ms 간격으로 두 번 재시도합니다. DLQ 전송을 확인한 뒤 원본 오프셋을 커밋합니다. DLQ 소비자는 유효한 예약의 `PENDING` 상태만 `FAILED`로 바꿉니다. 명시적 재처리는 내부 서비스 `BookingProcessor.recoverFailed`로 검증했습니다.

### 4. Kafka 선접수 비교 경로

기본 DB 선접수 API와 별도로 `TICKET_KAFKA_FIRST_ENABLED=true`를 설정하면 Kafka 선접수 경로를 사용할 수 있습니다. 새 입장권을 받은 후 `POST /api/v1/commands?userId=1`에 UUID 형식의 `Idempotency-Key` 헤더와 `{"eventId":1,"gradeId":1}`을 보냅니다.

- 브로커 수신 확인 후 HTTP 202와 requestId를 반환합니다. 발행 결과가 불확실하면 HTTP 503과 같은 요청 번호를 반환합니다. 재시도 시 새 입장권과 원래의 키를 사용합니다. 한 사용자에게 같은 키는 하나의 요청을 뜻하며 처음 처리된 내용이 유지됩니다.
- `GET /api/v1/commands/{requestId}?userId=1`로 조회합니다. 처리 전이나 존재하지 않는 요청은 UNKNOWN입니다. 소비자가 예약, 재고, Inbox, 처리 결과를 하나의 트랜잭션에 반영하면 CONFIRMED 또는 CANCELLED를 반환합니다. 중복 예약 등은 REJECTED, DLQ 격리 결과는 FAILED로 표시합니다.
- 기본 경로는 DB에서 접수 직후 상태를 조회할 수 있습니다. Kafka 선접수에서는 소비자 처리 전까지 DB에서 접수 여부를 확인할 수 없습니다. 두 경로의 멱등성 키 범위는 서로 독립적입니다.

## 📊 Verification

[네 가지 아키텍처 비교 및 재현 방법](conductor/day3-results.md) · [24회 측정 CSV](conductor/day3-runs.csv)

재고 400개에 400건을 제출한 로컬 시험의 3회 중앙값입니다. 동기 경로는 확정까지 기다리고 비동기 경로는 접수 직후 응답합니다.

| 경로 | 입장 포함 응답 P99 | 최종 확정 관측 P99 |
|---|---:|---:|
| MySQL 직접 처리 | 1,454ms | 1,469ms |
| Redis 입장 후 동기 처리 | 1,789ms | 1,809ms |
| Redis + DB 선접수 | 1,909ms | 4,965ms |
| Redis + Kafka 선접수 | 1,194ms | 3,028ms |


- [MySQL 직접 처리와 Redis 입장 제어](conductor/day1-results.md)
- [HTTP 경로별 지연과 HikariCP 사용량](conductor/day1-http.md)
- [Kafka 발행 실패, 중복 처리, DLQ 복구와 재고 검증](conductor/day2-results.md)

### 1. HTTP Load Test — JMeter

실행 중인 API의 대기열 진입 endpoint를 대상으로 JMeter 부하 테스트를 구성했습니다.

| 설정 | 값 |
|---|---:|
| Virtual Users | 1,000 |
| Ramp-up | 10 sec |
| Request | `POST /api/v1/queues/{eventId}/enter` |
| Tool | JMeter 5.6.3 |
| Environment | Local WSL2 / Docker |

기존 로컬 측정 기록:

| 지표 | 결과 |
|---|---:|
| Throughput | **320 req/s** |
| Average | **3.125 ms** |
| P99 | **15.4 ms** |
| Error Rate | **0%** |

> 로컬 단일 인스턴스 환경의 결과이며 프로덕션 처리량이나 수만 TPS를 의미하지 않습니다.

### 2. 비동기 예약 정합성 시험

MySQL 8, Redis 7.2 및 단일 Embedded Kafka 브로커에서 재고 500개에 요청 10,000건을 제출합니다. 100개 작업 스레드로 예약 서비스를 호출하고 Outbox·Inbox·예약 상태를 대조합니다. 접수 이후 취소된 건과 접수 이전 매진 거절을 구분합니다.

---

## 📦 Module Structure

```text
ticketing-system
├── ticketing-api
├── ticketing-domain
└── ticketing-infra
```

### `ticketing-api`

- REST API
- Application Service
- Kafka Consumer / DLQ Consumer
- Exception Handling
- Integration / Load-oriented Test

### `ticketing-domain`

- Booking / BookingStatus
- Event / SeatGrade
- OutboxEvent / OutboxStatus / BookingInbox
- Repository Interface
- Queue domain model

### `ticketing-infra`

- Redis Queue / Stock
- Kafka Topic Configuration
- Outbox Relay
- Flyway Migration

처음부터 서비스별 MSA로 분리하기보다, 학습 단계에서는 **하나의 배포 단위를 유지하면서 책임을 모듈로 분리하는 Modular Monolith 접근**을 선택했습니다.

---

## ⚙️ Runtime / Infrastructure

- Java 21
- Spring Boot 3.x
- Spring Data JPA
- MySQL 8
- Redis 7.x
- Apache Kafka
- Flyway
- Docker / Docker Compose
- JMeter
- JUnit 5

주요 설정:

- HikariCP max pool size: `30`
- `open-in-view: false`
- Virtual Threads enabled
- Kafka manual acknowledgment
- Kafka producer batching / compression 설정

---

## 🤖 AI-assisted Development

이 프로젝트는 아키텍처 학습과 빠른 검증을 목적으로 AI 도구를 적극적으로 활용했습니다.

AI를 활용한 영역:

- 반복 코드와 테스트 초안 작성
- 아키텍처 대안 탐색
- Kafka / Redis 설정 초안
- 실패 시나리오 테스트 케이스 생성

직접 검증한 영역:

- Redis Lua 원자성
- Booking / Outbox 트랜잭션 경계
- Inbox·재고·예약 상태 롤백
- Kafka Consumer / DLQ 처리 흐름
- 부하 테스트 결과와 최종 데이터 정합성

AI가 생성한 구현을 그대로 결과물로 간주하지 않고, 코드와 테스트를 통해 동작을 확인하고 수정하는 방식으로 사용했습니다.

---

## ⚠️ Scope & Known Limitations

이 프로젝트는 **Architecture Learning Demo**입니다.

현재 검증 범위:

- 로컬 단일 애플리케이션 인스턴스
- Redis Single Node
- 로컬 Kafka / Embedded Kafka 테스트
- MySQL 기반 예약 데이터
- JMeter / JUnit 기반 부하 및 정합성 검증

검증 범위에 포함하지 않은 항목:

- Multi-AZ
- 실제 Redis Cluster / Sentinel
- Kafka multi-broker 장애 복구
- 실제 Auto Scaling
- 다중 애플리케이션 인스턴스 간 Scale-out benchmark
- 운영 수준 Observability / Alerting

따라서 이 저장소는 프로덕션 수준의 고가용성 시스템을 주장하기보다, **고동시성 환경에서 발생하는 정합성·비동기 처리·실패 경계를 학습하고 코드로 검증한 프로젝트**로 보는 것이 정확합니다.

---

## 🚦 Getting Started

### Prerequisites

- Docker & Docker Compose
- Java 21

### Run Infrastructure

```bash
cd ticketing-system
docker compose up -d
```

### Run Application

```bash
./gradlew :ticketing-api:bootRun
```

### API Documentation

서버 실행 후 Swagger UI:

```text
http://localhost:8080/swagger-ui/index.html
```
