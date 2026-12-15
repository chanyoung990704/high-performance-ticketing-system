# Day 2 · Kafka 재전달과 예약 정합성

## 같은 예약이 두 번 도착하면

재고 3개인 등급에 PENDING 예약을 한 건 만들었다. 발행 실패를 반환하는 KafkaTemplate을 주입하고, 별도로 동일한 payload를 소비자에 두 번 전달했다. 초기 구현은 발행 완료를 확인하기 전에 SENT를 기록했다. 재고의 양수 조건은 두 번 모두 참이어서 재고가 두 번 줄었다.

| 실행 | 실패한 발행의 Outbox 상태 | 초기 재고 | 전달 횟수 | 최종 재고 |
|---|---|---:|---:|---:|
| 변경 전 | SENT | 3 | 2 | 1 |
| 변경 후 | FAIL | 3 | 2 | 2 |

기존 구현의 관측 로그는 `DAY2 failed_send=SENT initial=3 deliveries=2 remaining=1`이었다. 수정 후 [회귀 테스트](../ticketing-system/ticketing-api/src/test/java/com/ticketing/api/DayTwoRegressionTest.java)는 첫 번째 ACK에서 의도적으로 예외를 던진다. 이 시점에 DB 트랜잭션이 끝났고 예약이 CONFIRMED로 조회되는지 확인한 뒤 같은 메시지를 다시 전달한다.

## 해결 과정

### 1. 발행 성공과 실패 구분

예약과 Outbox를 함께 저장하면 DB 커밋 뒤 발행 작업을 복구할 수 있다. 다만 전송 호출만으로 발행 성공을 판정하면 비동기 오류를 놓친다. 반대로 브로커 응답을 DB 트랜잭션 안에서 기다리면 장애 중 커넥션이 장시간 점유된다.

Relay는 발행할 행을 선점하는 트랜잭션과 발행 결과를 기록하는 트랜잭션을 분리한다. 발행 성공 후 DB 기록에 실패하면 2분 뒤 재선점할 수 있다. 시도 번호가 달라진 과거 콜백은 무시한다. 재시도 때 payload의 messageId는 바뀌지 않는다.

첫 부하 시험에서는 생산자 스레드에서 건별 DB 처리를 하면서 전송 완료가 지연되고 시간 초과가 기록됐다. 현재는 최대 100건의 전송 결과가 모이면 별도 작업에서 결과를 기록한다. 성공과 실패가 섞인 배치에서 성공 건은 재시도하지 않는지 모의 발행기로 확인했다.

### 2. 재고 차감과 중복 검증의 범위

MySQL 조건부 UPDATE가 재고 하한을 지키고, 예약 행 잠금과 상태 조건이 같은 예약의 재확정을 막는다. 소비자 전용 Inbox의 기본 키는 메시지 UUID다. 예전 payload에는 예약 ID를 사용한 고정 키를 부여한다. Inbox 삽입과 재고 차감, 예약 상태 변경은 함께 커밋하거나 롤백한다. DB 커밋 이후 Kafka ACK를 수행한다.

HTTP `Idempotency-Key`는 사용자별 접수 중복을 차단한다. 동일한 요청을 재접수하려면 입장권을 다시 받아야 한다. 메시지 ID는 Kafka 전달 단위, 예약 ID는 비즈니스 처리 단위다.

## 장애 검증

[Kafka 통합 테스트](../ticketing-system/ticketing-api/src/test/java/com/ticketing/api/DayTwoKafkaTest.java)는 MySQL 8, Redis 7.2, 단일 Spring Embedded Kafka KRaft 브로커로 실행했다.

| 주입 조건 | 관측 결과 |
|---|---|
| MySQL 트리거로 Outbox INSERT 거부 | 예약도 롤백되어 해당 공연 예약 0건 |
| 새 입장권으로 동일 사용자·동일 키 재접수 | 동일 예약 ID 반환, Outbox 1건 |
| 생산자 연결을 닫힌 포트로 변경 | PENDING 및 FAIL 유지, 재고 2개 유지 |
| 생산자 연결 복구 | 재발행 후 SENT 및 CONFIRMED |
| SENT 기록을 되돌려 재발행한 뒤 같은 payload 100회 추가 전송, 새 메시지 ID로 같은 예약 1회 전송 | 마지막 레코드까지 그룹 오프셋 커밋 확인, 해당 예약의 Inbox 1건, 재고 2개에서 1개로 감소 |
| 예약 확정 UPDATE에 MySQL 오류 주입 | 소비자 재시도 후 DLQ 처리로 FAILED, 해당 Inbox 0건, 재고 1개 유지 |
| 오류 제거 후 명시적 복구 두 번과 늦은 실패 통지 | CONFIRMED 유지, 추가 차감 없음 |
| 재고 소진 전 접수하고 소진 후 처리 | CANCELLED, 잔여 재고 0개 |

실제 프로세스 강제 종료나 다중 브로커 장애는 시험하지 않았다. ACK 유실은 콜백 예외로, 발행 성공 직후 상태 기록 유실은 Outbox 상태 복원으로 모사했다. 장애 복구 시험은 요청 경로와 소비자 경계를 분리하기 위해 Relay를 수동 호출했다.

## 10,000건 비동기 예약 실험

[부하 테스트](../ticketing-system/ticketing-api/src/test/java/com/ticketing/api/PerformanceLoadTest.java)는 Redis에서 입장권 10,000개를 먼저 발급하고 100개 작업 스레드로 예약 서비스를 호출한다. 자동 Relay와 실제 Kafka 소비자를 사용한다. 재고 500개를 초과하는 요청을 모두 입장시키는 조건이다. HTTP 응답 시간 또는 입장 제어 성능 실험과 구분한다.

| 항목 | 최종 실행 |
|---|---:|
| 예약 요청 / 접수 | 10,000 / 10,000 |
| 접수 시 매진 거절 | 0 |
| CONFIRMED / CANCELLED | 500 / 9,500 |
| 최종 PENDING / FAILED | 0 / 0 |
| 초기 재고 / 잔여 재고 | 500 / 0 |
| 사용자 수 / 요청 키 수 | 10,000 / 10,000 |
| Outbox SENT / Inbox | 10,000 / 10,000 |
| 예약 ID 및 메시지 UUID 대조 불일치 | 0 |

첫 실행과 결과 저장 방식을 변경한 두 번째 실행 모두 500건이 확정되고 9,500건이 취소됐다. 최종 실행에서 소비자 로그에 커넥션 획득 시간 초과가 기록됐다. 당시 풀 30개가 모두 사용 중이었고 대기 스레드는 73개였다. 재시도 이후 수동 개입 없이 미처리 예약이 0건으로 수렴했다. 모든 Outbox의 발행 시도는 1회였다. 소비자 재시도는 생산자 재발행과 별개다.

```text
TicketingPool - Connection is not available, request timed out after 3115ms (total=30, active=30, idle=0, waiting=73)
DAY2 requests=10000 accepted=10000 soldOut=0 confirmed=500 cancelled=9500 remaining=0
```

입장권을 한꺼번에 발급하면 예약 접수 트랜잭션과 소비자가 같은 풀에서 경쟁할 수 있다. 이 결과는 비동기 환경의 최종 정합성을 검증한다. 대기열의 실제 승인 속도를 조정했을 때의 타임아웃 발생률이나 전체 서비스의 최대 처리량은 측정하지 않았다.

## 재현 방법

JDK 21과 Docker를 사용한다. 테스트용 MySQL 8 컨테이너 이름은 `ticket-mysql`, 바인딩은 `127.0.0.1:3306`이며 컨테이너의 MYSQL_ROOT_PASSWORD 환경 변수를 이용한다. 스크립트는 새 DB를 생성하고 Redis 컨테이너는 실행 후 종료한다. API 회귀 시험에서는 로컬 Kafka 관리 연결을 사용하고 Kafka 통합·부하 시험은 테스트 전용 Embedded Kafka를 사용한다.

```bash
cd ticketing-system
bash scripts/day2.sh
bash scripts/test-queue.sh
bash scripts/day2.sh load
```

마지막 명령의 첫 줄에 출력되는 스키마를 선택해 [검증 SQL](../ticketing-system/scripts/day2-audit.sql)을 실행한다. 재실행하면 새로운 DB가 생성되므로 이전 시험이 남긴 예약이 결과에 섞이지 않는다. 주입한 실패는 테스트 로그에 오류로 표시된다. Gradle의 성공 여부와 마지막 DB 상태를 함께 확인한다.

## 남은 한계

- 처리 기한보다 늦은 브로커 응답이나 Relay 중단은 재발행을 유발할 수 있다. 재전달을 전제로 DB 상태를 보호한다.
- 자동 재시도 중인 Outbox의 보존·경보 정책, 수동 DLQ 복구 UI, 다중 인스턴스 장애 조치는 검증 범위 밖이다.
- 예약 접수 DB 쓰기가 여전히 필요하다. Day 3에서는 접수 시 Kafka에 먼저 쓰는 경로와 비교해 커넥션 대기, 접수 기록의 내구성, 최종 상태 조회 비용을 평가한다.
