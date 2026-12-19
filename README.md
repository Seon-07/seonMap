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
    runtimeOnly 'com.seon:seonmap:1.0.0'
}
```

설정 없이 `127.0.0.1:6379` 로 동작한다. 포트를 바꾸려면 원래 쓰던 Redis 설정만 바꾸면 된다.

```yaml
spring:
  data:
    redis:
      port: 6380
```

### zest 에 붙이기

1. `gradle/libs.versions.toml` 의 `[libraries]` 에 `seonmap = { module = "com.seon:seonmap", version = "1.0.0" }` 추가
2. `apps/bootstrap/build.gradle` 에 `runtimeOnly libs.seonmap` 추가
3. `docker-compose.yml` 의 `redis` 는 더 이상 필요 없다
4. `.gitignore` 에 `data/` 추가

루트 `build.gradle` 의 `repositories` 에 위의 seonMap 저장소도 추가한다. core 저장소 주소로는 받을 수 없다.

## 설정

| 키 | 기본값 | 설명 |
| :--- | :--- | :--- |
| `seonmap.enabled` | `true` | 진짜 Redis 를 쓸 때는 `false` |
| `seonmap.host` | `127.0.0.1` | 내부 주소가 아니면 비밀번호 필수 |
| `seonmap.port` | `spring.data.redis.port`, 없으면 `6379` | |
| `seonmap.password` | `spring.data.redis.password` | |
| `seonmap.persistence` | `true` | `false` 면 메모리에만 저장 |
| `seonmap.file` | `./data/seonmap.aof` | 앱마다 달라야 한다 |
| `seonmap.max-clients` | `1000` | 동시 연결 수 |

`spring.data.redis.url` 은 읽지 않는다. URL 로 설정했다면 `seonmap.port` 와 `seonmap.password` 를 따로 지정한다.

한 서버에 앱을 여러 개 띄우면 앱마다 포트와 파일을 다르게 지정한다. 컨테이너에서는 `seonmap.file` 이 있는 폴더를 볼륨으로 연결해야 재배포 후에도 데이터가 남는다.

## 저장 방식

- 쓰기 명령을 파일에 추가한 뒤 응답하고, 1초마다 디스크에 동기화한다
- 앱만 죽으면 응답한 쓰기는 남는다. 전원이 나가거나 OS 가 멈추면 최근 약 1초를 잃을 수 있다
- 켤 때마다, 그리고 64MB 를 넘고 두 배로 커졌을 때 현재 데이터만 남기고 파일을 줄인다
- 파일 끝이 잘렸으면 잘린 명령만 버린다. 중간이 손상됐으면 기동을 멈춘다
- 디스크가 가득 차면 쓰기 명령을 `MISCONF` 오류로 거부하고, 공간이 생기면 스스로 풀린다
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

## 테스트

```bash
./gradlew check
```

## 배포

`write:packages` 권한 토큰으로 실행한다. 같은 버전은 다시 올릴 수 없으므로 바꾼 뒤에는 `build.gradle` 의 `version` 을 올린다.

```bash
./gradlew check publish
```
