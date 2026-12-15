# High-Performance Ticketing System

예매 시작과 동시에 수천 명이 몰리는 상황을 가정해 Spring Boot로 티켓 예매 시스템을 만들었습니다. **DB에 몰리는 요청을 어떻게 줄일지**, **같은 예약이 여러 번 들어와도 재고를 한 번만 차감하려면 어떻게 해야 할지** 실험했습니다.

![Redis 대기열을 통과한 예매 요청을 MySQL과 Outbox에 먼저 저장하는 방식과 Kafka에 먼저 보내는 방식의 처리 흐름](docs/booking.png)

## 대기열을 두면 예매가 더 빨라질까?

Redis 대기열로 입장 속도를 조절하고, 예약을 MySQL에 먼저 저장할 때와 Kafka에 먼저 보낼 때를 비교했습니다. 사용자가 접수 응답을 받는 시간과 실제로 예약이 확정되는 시간을 따로 쟀습니다.

| 처리 방식 | 입장 대기를 포함한 응답 P99 | 예약 확정까지 걸린 시간 P99 |
| --- | ---: | ---: |
| MySQL에서 바로 처리 | 1,454ms | **1,469ms** |
| Redis 대기열 → MySQL에서 바로 처리 | 1,789ms | 1,809ms |
| Redis 대기열 → MySQL에 접수 → Kafka로 확정 요청 | 1,909ms | 4,965ms |
| Redis 대기열 → Kafka에 접수 → MySQL에서 확정 | **1,194ms** | 3,028ms |

로컬에서 좌석 400개를 두고 1초 동안 예매 요청 400건을 보내도록 설정했습니다. 각 방식으로 3회씩 측정한 P99의 중앙값입니다.

Redis 대기열을 두자 DB 커넥션을 기다리는 스레드 수의 최댓값은 190개에서 137개로 줄었지만, 사용자가 예약을 확정받기까지는 더 오래 걸렸습니다. **접수 응답은 Kafka에 먼저 보냈을 때, 예약 확정은 MySQL에서 바로 처리했을 때 가장 빨랐습니다.**

기본 API는 예약을 MySQL에 먼저 저장합니다. 사용자가 접수 직후 예약 번호로 진행 상황을 조회할 수 있고, Kafka에 보내지 못한 요청도 DB에서 찾아 다시 보낼 수 있기 때문입니다.

[실험 조건과 결과](conductor/day3-results.md) · [24회 측정값](conductor/day3-runs.csv) · [Redis 입장 속도와 DB 커넥션 대기 시간](conductor/day1-http.md)

## 같은 예약이 두 번 처리되면?

재고가 3개일 때 같은 Kafka 메시지를 두 번 처리했더니 1개만 남았습니다. 재고가 남아 있는지만 확인하고, 이미 처리한 예약인지는 확인하지 않았기 때문입니다.

- **접수할 때** 예약과 Kafka에 보낼 메시지(Outbox)를 한 트랜잭션에 저장합니다. Kafka가 수신을 확인한 건만 전송 완료로 표시합니다.
- **확정할 때** Inbox에 기록한 메시지 ID로 중복을 걸러냅니다. 다른 ID로 같은 예약이 들어와도 `PENDING` 상태일 때만 처리합니다. 재고 차감과 예약 상태 변경을 함께 커밋한 뒤 Kafka에 처리 완료를 알립니다.

수정 후 같은 메시지를 100회 더 보내도 재고는 한 번만 줄었습니다. 별도 시험에서는 재고 500개에 10,000건을 접수해 **확정 500건, 재고 부족으로 취소 9,500건, 미처리 0건**을 확인했습니다.

[장애 재현과 복구 과정](conductor/day2-results.md) · [예약 처리 코드](ticketing-system/ticketing-api/src/main/java/com/ticketing/api/service/BookingProcessor.java)

## 비교 실험 실행

JDK 21, Docker, Python 3(`aiohttp`)가 필요합니다. MySQL 8 컨테이너는 이름을 `ticket-mysql`로 지정하고, `MYSQL_ROOT_PASSWORD`를 설정한 뒤 `127.0.0.1:3306`에 연결해 둡니다. 테스트를 실행하면 Redis와 Kafka가 자동으로 시작됩니다.

```bash
cd ticketing-system
bash scripts/day3.sh
```

실행할 때마다 별도 MySQL 데이터베이스를 만들고, 측정 결과는 `build/day3_*/summary.csv`에 저장합니다.
