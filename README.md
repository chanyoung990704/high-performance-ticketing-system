# 🎟️ High-Performance Ticketing System

> SENTINEL 프로젝트 이후 고동시성·분산 처리 아키텍처에 관심이 생겨, 티켓팅 도메인을 통해 **대기열, 재고 정합성, 비동기 이벤트 처리, DB-Kafka 일관성**을 학습·검증한 Architecture Demo Project입니다.

실서비스 완성품을 목표로 하기보다, 순간적으로 요청이 몰리는 환경에서 **어떤 책임을 Redis·DB·Kafka에 둘 것인지**, 그리고 **실패 경계를 어떻게 분리할 것인지**를 실험하는 데 목적을 두었습니다.

- Redis Sorted Set 기반 대기열
- Redis Lua 기반 원자적 재고 차감
- Kafka 기반 예약 확정 비동기화
- Transactional Outbox 기반 이벤트 발행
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
flowchart LR
    C[Client]

    Q[Queue API]
    RQ[(Redis Sorted Set)]

    B[Booking API]
    RS[(Redis Stock)]

    DB[(MySQL)]
    O[Outbox Event]

    RELAY[Outbox Relay]
    K[Kafka]
    CON[Booking Consumer]
    DLQ[DLQ Consumer]

    C --> Q
    Q --> RQ

    C --> B
    B --> RS

    B -->|PENDING Booking| DB
    B -->|same DB transaction| O

    O --> RELAY
    RELAY -->|eventId key| K

    K --> CON
    CON -->|CONFIRMED / CANCELLED| DB

    CON -->|failure| DLQ
    DLQ -->|FAILED| DB
```

### Request Flow

```text
1. Client → Queue API
2. Redis Sorted Set에 대기 순서 저장
3. 입장 허가된 사용자만 Booking API 호출 가능
4. Redis Lua로 재고 확인 + 차감
5. Booking(PENDING) + OutboxEvent를 동일 DB 트랜잭션에 저장
6. Outbox Relay가 Kafka booking-created 토픽으로 전달
7. Consumer가 DB 재고를 반영하고 CONFIRMED / CANCELLED 결정
8. 처리 실패 시 DLQ로 격리하고 Booking을 FAILED로 전환
```

---

## 🧠 Architecture Decisions

| 문제 | 단순한 접근 | 선택 | 판단 |
|---|---|---|---|
| 순간 요청 집중 | 모든 요청을 즉시 DB로 전달 | **Redis Sorted Set** | 시스템 진입 속도와 순서를 제어 |
| 동시 재고 차감 | 조회 후 UPDATE | **Redis Lua** | 재고 확인과 차감을 하나의 원자 연산으로 수행 |
| 예약 확정 | API 요청에서 동기 처리 | **Kafka** | 요청 생명주기와 후속 확정 처리 분리 |
| DB 저장 후 Kafka 발행 실패 | DB commit 후 직접 publish | **Transactional Outbox** | 예약 상태와 발행 대상 이벤트를 같은 DB 트랜잭션에 기록 |
| Consumer 실패 | 로그만 남김 | **DLQ + FAILED 상태** | 실패 작업을 별도 경로로 격리 |
| 구조 분리 | 처음부터 서비스별 MSA | **Gradle Multi-Module** | 하나의 배포 단위를 유지하면서 API / Domain / Infra 책임 분리 |

---

## 1. Redis Waiting Queue

Redis를 하나의 용도로만 사용하지 않고 자료구조별 책임을 나눴습니다.

| Redis 자료구조 | 역할 |
|---|---|
| Sorted Set `queue:{eventId}` | 사용자 대기 순서 |
| Set `active:{eventId}` | 입장 허용 사용자 |
| Set `booked:{eventId}` | 중복 예매 방지 |
| String `remain:{eventId}:{gradeId}` | 좌석 재고 |

대기열은 진입 시각을 score로 사용한 Sorted Set으로 구성하고, 스케줄러가 일정 수의 사용자를 active Set으로 이동시킵니다.

> 현재 데모 구현에서는 활성 대기열 검색을 단순화하기 위해 `KEYS queue:*`를 사용합니다. 실제 운영 환경에서는 keyspace blocking을 피하기 위해 이벤트 목록을 별도로 관리하거나 `SCAN` 기반 접근이 필요합니다.

---

## 2. Atomic Stock with Redis Lua

재고 차감을 애플리케이션에서 `GET → 판단 → DECR`로 나누면 명령 사이에 다른 요청이 끼어들 수 있습니다.

따라서 재고 확인과 차감을 하나의 Lua Script에서 수행했습니다.

```lua
local remain = tonumber(redis.call('GET', KEYS[1]))
if remain == nil or remain <= 0 then
    return 0
end
redis.call('DECR', KEYS[1])
return 1
```

이를 통해 Redis 내부에서 재고 확인과 감소를 하나의 원자적 연산으로 처리합니다.

---

## 3. Redis ↔ DB Failure Boundary

예약 처리에서는 Redis 재고를 먼저 감소시킨 뒤 DB에 Booking을 저장합니다.

문제는 Redis 감소 이후 DB 저장이 실패하면 Redis에만 감소된 재고가 남을 수 있다는 점입니다.

이를 보완하기 위해 DB 트랜잭션 rollback을 감지하고 감소시킨 Redis 재고를 다시 복구하도록 처리했습니다.

```text
Redis DECR
    ↓
DB Transaction
    ├─ COMMIT   → 정상 진행
    └─ ROLLBACK → Redis INCR 보상
```

이 방식은 Redis와 DB를 하나의 분산 트랜잭션으로 묶는 것이 아니라, **실패 시 보상 동작을 명시적으로 두는 방식**입니다.

---

## 4. Kafka Async Processing

Booking API는 최종 확정을 요청 경로에서 처리하지 않고 `PENDING` 상태를 먼저 반환합니다.

```text
Client
  ↓
Booking API
  ↓
PENDING 저장
  ↓
Outbox
  ↓
Kafka
  ↓
Consumer
  ↓
CONFIRMED / CANCELLED
```

Consumer는 `booking-created` 토픽을 구독하고 DB 재고를 반영합니다.

- Consumer concurrency: `3`
- `eventId`를 Kafka partition key로 사용
- auto commit 비활성화
- manual acknowledgment 사용
- 처리 실패 시 `booking-created.DLQ`로 전달

동일 이벤트의 메시지가 같은 partition key를 사용하도록 구성했지만, 이것만으로 전체 시스템 수준의 순서를 보장한다고 가정하지는 않습니다.

---

## 5. Transactional Outbox

DB commit 이후 Kafka를 직접 발행하는 구조에는 다음 실패 구간이 존재합니다.

```text
Booking DB Commit
        ↓
   Process Crash
        ↓
Kafka Publish
```

DB에는 예약이 저장됐지만 Kafka 이벤트가 발행되지 않을 수 있습니다.

따라서 `Booking(PENDING)`과 `OutboxEvent(INIT)`를 **동일한 DB 트랜잭션** 안에서 저장하고, 별도의 `OutboxRelay`가 Kafka로 전달하도록 분리했습니다.

```text
@Transactional
Booking 저장
    +
OutboxEvent 저장
        ↓
COMMIT
        ↓
Outbox Relay
        ↓
Kafka
```

### Current Limitation

현재 Relay는 `KafkaTemplate.send()` 호출 직후 Outbox 상태를 SENT로 변경합니다.

따라서 이 구현을 **DB와 Kafka가 하나의 원자적 트랜잭션으로 동작한다**거나 **메시지 유실이 완전히 제거됐다**고 보지는 않습니다.

추가 개선 대상으로 다음을 두고 있습니다.

- Kafka publish result 확인 후 SENT 처리
- publish 실패 재시도 정책
- 여러 Relay 인스턴스 실행 시 polling 경쟁 제어
- SENT / FAILED 이벤트 정리 정책

---

## 6. DLQ and Failure State

Booking Consumer 처리 중 예외가 발생하면 원본 메시지를 DLQ로 전달하고 acknowledgment 합니다.

DLQ Consumer는 해당 Booking을 `FAILED` 상태로 변경해 실패 작업을 정상 처리 흐름과 분리합니다.

```text
booking-created
      ↓
Consumer
  ├─ success → CONFIRMED / CANCELLED
  └─ failure → booking-created.DLQ
                     ↓
                DLQ Consumer
                     ↓
                   FAILED
```

현재 데모에서는 DLQ를 통해 실패 상태를 명시적으로 남기는 데 초점을 두었으며, 자동 재처리 / backoff / 수동 복구 UI까지는 구현 범위에 포함하지 않았습니다.

---

## 📊 Verification

성능 수치와 동시성 검증은 **테스트 목적과 범위를 구분해서** 기록합니다.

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

### 2. Concurrency / Consistency Verification — JUnit

애플리케이션 흐름과 최종 상태 정합성을 확인하기 위해 별도 테스트를 구성했습니다.

| 항목 | 설정 |
|---|---:|
| Requests | 10,000 |
| Stock | 500 |
| Executor Threads | 200 |
| Kafka | Embedded Kafka |
| DB | Test Profile |

검증 항목:

- 성공 요청 수가 설정 재고와 일치하는지 확인
- 최종 `CONFIRMED` 건수가 설정 재고와 일치하는지 확인
- DB 저장 실패 시 Redis 재고 보상 호출 확인
- Consumer 처리 실패 시 DLQ → `FAILED` 상태 전환 확인

> 이 테스트에서 `QueueService`는 일부 시나리오를 격리하기 위해 Mock 처리합니다. 따라서 이 테스트를 Redis 자체의 실제 부하 성능 측정으로 해석하지 않습니다.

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
- OutboxEvent / OutboxStatus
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
- Redis → DB rollback 보상 흐름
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
