# Day 1 · MySQL 직접 처리와 Redis 입장 제어

같은 좌석 등급을 대상으로 500건을 처리했다. 두 경로 모두 요청마다 커넥션을 한 번씩 획득했다. Redis로 입장을 분산하자 평균 커넥션 획득 시간이 줄었고, 마지막 요청까지 완료하는 시간은 늘었다. 대기 위치와 처리 시간 사이의 선택이 [첫 번째 포트폴리오 사례](day3-portfolio.md)의 핵심이다.

## 측정 결과

각 조건 3회, 아래는 회차별 평균 획득 시간과 전체 소요 시간 각각의 중앙값이다. 워밍업과 별도 중복 검증은 제외했다.

| 초기 재고 | 경로 | 평균 커넥션 획득 시간 | 500건 완료 | 확정 / 매진 | 최종 재고 |
| ---: | --- | ---: | ---: | ---: | ---: |
| 100 | MySQL 직접 | 163.119 ms | 974 ms | 100 / 400 | 0 |
| 100 | Redis 입장 제어 | 1.015 ms | 2,795 ms | 100 / 400 | 0 |
| 500 | MySQL 직접 | 250.296 ms | 1,558 ms | 500 / 0 | 0 |
| 500 | Redis 입장 제어 | 0.263 ms | 2,730 ms | 500 / 0 | 0 |

매회 확정 응답과 DB의 CONFIRMED 건수가 일치했다. 12회 합계 요청 6,000건 중 확정 3,600건, 매진 2,400건, 초과 판매 0건이다. 별도 시험에서 같은 사용자의 두 번째 예약이 DB 제약으로 거절되면 재고 차감도 롤백됐다. 입장권 없이 호출한 1건은 커넥션을 얻기 전에 거절됐다.

## 재현 조건과 한계

- Java 21, Spring Boot 3.3.4, 단일 MySQL 8.0.46, Redis 7.2, HikariCP 최대 10개. 같은 JVM에서 경로별 50건 워밍업 후 순서를 바꿔 반복했다.
- 서비스 계층에 작업 500개를 제출하고 스레드 100개로 실행했다. 한 작업이 끝나면 다음 작업을 시작한다. 외부 HTTP에서 동시 사용자 500명을 재현한 시험은 아니다.
- V2는 50ms 간격으로 최대 10명씩, 공연별 1초 고정 구간에 최대 200명을 승인한다. 미사용 입장권 상한 10개는 진행 중인 DB 작업 수와 다르다. 상태를 50ms마다 확인하고 입장권을 한 번 소비한 뒤 V1과 같은 트랜잭션을 호출한다.
- 공연·사용자별 PENDING 또는 CONFIRMED 1건을 허용한다고 가정했다. V8 적용 전 기존 중복과 NULL 상태를 점검해야 한다. 기존 운영 경로를 전환하지 않고 새 스키마에서 검증했다.
- Hikari 획득 시간은 Micrometer 누적 시간 차이를 획득 횟수 차이로 나눴다. Outbox 스케줄러와 Kafka 소비를 비활성화했고 매회 획득 수 500을 검증했다. 획득 시간은 SQL 실행 시간이나 사용자 응답 시간이 아니다.
- 첫 회와 이후 회차 편차가 크다. 고정 도착률 HTTP 부하, P99, 락 대기, 풀 크기별 결과와 입장 대기는 추가 검증한다. 현재 수치를 운영 성능이나 Kafka의 효과로 인용하지 않는다.

## 실행

ticketing-system에서 JDK 21과 Docker를 사용한다. scripts/day1.sh는 127.0.0.1:3306에 매핑된 ticket-mysql 컨테이너와 MYSQL_ROOT_PASSWORD 환경 변수를 전제로 한다. 실행마다 별도 MySQL 스키마를 만들어 보존하고 Redis 컨테이너는 종료한다. 기존 Kafka 관리 연결은 로컬 9092를 사용한다.

```bash
bash scripts/test-queue.sh
bash scripts/day1.sh
grep '^DAY1 ' ticketing-api/build/test-results/test/*DayOneTest.xml
```

## 원자료

```text
DAY1 gated=false users=50 stock=50 confirmed=50 elapsedMs=445 acquisitions=50 meanAcquireMs=147.710
DAY1 gated=true users=50 stock=50 confirmed=50 elapsedMs=465 acquisitions=50 meanAcquireMs=0.721
DAY1 gated=false users=500 stock=100 confirmed=100 elapsedMs=1961 acquisitions=500 meanAcquireMs=320.620
DAY1 gated=true users=500 stock=100 confirmed=100 elapsedMs=3307 acquisitions=500 meanAcquireMs=36.402
DAY1 gated=true users=500 stock=500 confirmed=500 elapsedMs=2982 acquisitions=500 meanAcquireMs=12.722
DAY1 gated=false users=500 stock=500 confirmed=500 elapsedMs=1816 acquisitions=500 meanAcquireMs=286.562
DAY1 gated=true users=500 stock=100 confirmed=100 elapsedMs=2754 acquisitions=500 meanAcquireMs=0.403
DAY1 gated=false users=500 stock=100 confirmed=100 elapsedMs=974 acquisitions=500 meanAcquireMs=163.119
DAY1 gated=false users=500 stock=500 confirmed=500 elapsedMs=1558 acquisitions=500 meanAcquireMs=250.296
DAY1 gated=true users=500 stock=500 confirmed=500 elapsedMs=2730 acquisitions=500 meanAcquireMs=0.263
DAY1 gated=false users=500 stock=100 confirmed=100 elapsedMs=822 acquisitions=500 meanAcquireMs=129.117
DAY1 gated=true users=500 stock=100 confirmed=100 elapsedMs=2795 acquisitions=500 meanAcquireMs=1.015
DAY1 gated=true users=500 stock=500 confirmed=500 elapsedMs=2653 acquisitions=500 meanAcquireMs=0.009
DAY1 gated=false users=500 stock=500 confirmed=500 elapsedMs=1440 acquisitions=500 meanAcquireMs=226.923
```

후속 [HTTP 부하 테스트와 풀 크기 비교](day1-http.md)에서 서버 스레드와 유입량 제한에 따른 차이를 확인했다.
