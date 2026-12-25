# seonMap

Redis 를 설치하지 않고 Spring Data Redis 를 쓰기 위한 내장 저장소. 의존성을 추가하면 앱과 함께 켜지고, 같은 JVM 안에서 Redis 통신 규약(RESP2/RESP3)으로 응답한다.

- Java 21, 런타임 의존성 0개
- 기존 `RedisTemplate` 코드를 그대로 사용
- 재시작해도 데이터 유지
- 앱 인스턴스 하나로 운영하는 개인 프로젝트용

## 빠른 시작

GitHub Packages 에서 받는다. 공개 패키지도 인증이 필요하므로 `read:packages` 권한 토큰을 `~/.gradle/gradle.properties` 에 `gpr.user`, `gpr.key` 로 넣는다.

```gradle
repositories {
    mavenCentral()
    maven {
        url = uri('https://maven.pkg.github.com/Seon-07/seonMap')
        credentials {
            username = project.findProperty('gpr.user') ?: System.getenv('GITHUB_USERNAME')
            password = project.findProperty('gpr.key') ?: System.getenv('GITHUB_TOKEN')
        }
    }
}

dependencies {
    implementation 'org.springframework.boot:spring-boot-starter-data-redis'
    runtimeOnly 'com.seon:seonmap:1.0.1'
}
```

설정 없이 `127.0.0.1:6379` 로 동작한다. 포트를 바꾸려면 원래 쓰던 Redis 설정만 바꾸면 된다.

```yaml
spring:
  data:
    redis:
      port: 6380
```

## 설정

| 키 | 기본값 | 설명 |
| :--- | :--- | :--- |
| `seonmap.enabled` | 자동 | 지정하지 않으면 `spring.data.redis` 가 다른 서버를 가리킬 때만 꺼진다. `true` 면 항상 켜고 `false` 면 끈다 |
| `seonmap.host` | `127.0.0.1` | 내부 주소가 아니면 비밀번호 필수 |
| `seonmap.port` | `spring.data.redis.port`, 없으면 `6379` | `0` 이면 빈 포트를 골라 클라이언트 설정에도 넣는다. `spring.data.redis.url` 과는 함께 쓸 수 없다 |
| `seonmap.password` | `spring.data.redis.password` | |
| `seonmap.persistence` | `true` | `false` 면 메모리에만 저장 |
| `seonmap.file` | `./data/seonmap.aof` | 앱마다 달라야 한다 |
| `seonmap.recover` | `false` | `true` 면 파일이 손상돼도 그 앞까지 살려서 켠다 |
| `seonmap.max-clients` | `1000` | 동시 연결 수 |

`spring.data.redis` 의 `host` 나 `url` 이 내부 주소가 아니거나 `sentinel`, `cluster`, `masterreplica` 설정이 있으면 진짜 Redis 를 쓰는 것으로 보고 켜지 않는다. 그래도 켜려면 `seonmap.enabled=true` 나 `seonmap.host` 를 지정한다. `url` 에서는 호스트만 읽으므로 내부 주소를 URL 로 설정했다면 `seonmap.port` 와 `seonmap.password` 를 따로 지정한다.

한 서버에 앱을 여러 개 띄우면 앱마다 포트와 파일을 다르게 지정한다. 컨테이너에서는 `seonmap.file` 이 있는 폴더를 볼륨으로 연결해야 재배포 후에도 데이터가 남는다.

## 저장 방식

- 쓰기 명령을 파일에 추가한 뒤 응답하고, 1초마다 디스크에 동기화한다
- 앱만 죽으면 응답한 쓰기는 남는다. 전원이 나가거나 OS 가 멈추면 최근 약 1초를 잃을 수 있다
- 켤 때마다, 그리고 64MB 를 넘고 두 배로 커졌을 때 현재 데이터만 남기고 파일을 줄인다
- 파일 끝이 덜 쓰였거나 0 으로 채워졌으면 그 부분만 버리고 켠다. 덜 쓰인 부분은 `<파일>.damaged-<시각>` 에 남긴다
- 중간이 손상됐으면 기동을 멈춘다. 다만 길이 값이 파일 끝을 넘게 깨지면 덜 쓰인 것과 구분되지 않아, 그 뒤를 모두 위 파일에 남기고 켠다
- `seonmap.recover=true` 면 손상된 원본을 `<파일>.damaged-<시각>` 으로 남겨 두고 손상 앞까지 살린다. 그 뒤의 데이터는 버려진다
- 디스크가 가득 차면 쓰기 명령을 `MISCONF` 오류로 거부하고, 공간이 생기면 최대 30초 안에 스스로 풀린다
- 파일은 암호화하지 않으며 소유자만 읽을 수 있다

## 지원 명령

| 분류 | 명령 |
| :--- | :--- |
| string | `GET` `SET` `SETNX` `SETEX` `PSETEX` `GETSET` `GETDEL` `GETEX` `MGET` `MSET` `MSETNX` `INCR` `DECR` `INCRBY` `DECRBY` `INCRBYFLOAT` `APPEND` `STRLEN` `GETRANGE` |
| 키 | `DEL` `UNLINK` `EXISTS` `TOUCH` `TYPE` `KEYS` `SCAN` `RENAME` `RENAMENX` `EXPIRE` `PEXPIRE` `EXPIREAT` `PEXPIREAT` `TTL` `PTTL` `EXPIRETIME` `PEXPIRETIME` `PERSIST` |
| list | `LPUSH` `RPUSH` `LPUSHX` `RPUSHX` `LPOP` `RPOP` `LLEN` `LRANGE` `LINDEX` `LSET` `LREM` `LTRIM` `LMOVE` `RPOPLPUSH` |
| hash | `HSET` `HMSET` `HSETNX` `HGET` `HMGET` `HGETALL` `HDEL` `HEXISTS` `HLEN` `HKEYS` `HVALS` `HSTRLEN` `HINCRBY` `HINCRBYFLOAT` `HSCAN` |
| set | `SADD` `SREM` `SMEMBERS` `SCARD` `SISMEMBER` `SMISMEMBER` `SMOVE` `SPOP` `SRANDMEMBER` `SINTER` `SUNION` `SDIFF` `SINTERSTORE` `SUNIONSTORE` `SDIFFSTORE` `SSCAN` |
| zset | `ZADD` `ZINCRBY` `ZREM` `ZSCORE` `ZMSCORE` `ZCARD` `ZCOUNT` `ZRANK` `ZREVRANK` `ZRANGE` `ZREVRANGE` `ZRANGEBYSCORE` `ZREVRANGEBYSCORE` `ZREMRANGEBYSCORE` `ZREMRANGEBYRANK` `ZPOPMIN` `ZPOPMAX` `ZSCAN` |
| 트랜잭션 | `MULTI` `EXEC` `DISCARD` `WATCH` `UNWATCH` |
| Pub/Sub | `PUBLISH` `SUBSCRIBE` `UNSUBSCRIBE` `PSUBSCRIBE` `PUNSUBSCRIBE` |
| 서버 | `PING` `ECHO` `AUTH` `HELLO` `SELECT` `CLIENT` `CONFIG GET` `INFO` `TIME` `DBSIZE` `FLUSHDB` `FLUSHALL` `RESET` `QUIT` |

## 지원하지 않는 것

부르면 조용히 넘어가지 않고 오류로 응답한다.

- Lua 스크립트(`EVAL`, `EVALSHA`)와 이를 쓰는 Redisson
- 블로킹 명령(`BLPOP` 등), Stream, Geo, 비트 연산, zset 사전순 범위
- 클러스터, 복제, TLS

메모리 상한과 자동 삭제가 없다. 만료 시간 없이 계속 쌓이는 키는 앱 메모리를 채우므로 TTL 을 지정한다.

구독 메시지가 32MB 넘게 밀린 구독자는 연결을 끊는다. Redis 의 기본 한도와 같다.

## 테스트

앱의 테스트에서는 빈 포트와 메모리 저장을 쓴다. 컨텍스트가 여러 개 떠도 겹치지 않는다.

```yaml
spring:
  data:
    redis:
      port: 0
seonmap:
  persistence: false
```

seonMap 자체의 테스트는 `./gradlew check` 로 돌린다.

## 배포

`write:packages` 권한 토큰으로 실행한다. 같은 버전은 다시 올릴 수 없으므로 바꾼 뒤에는 `build.gradle` 의 `version` 을 올린다.

```bash
./gradlew check publish
```
