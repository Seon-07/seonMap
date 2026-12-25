package com.seonmap.spring;

import com.seonmap.SeonMapConfig;
import com.seonmap.SeonMapServer;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.System.Logger.Level;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 의존성만 추가하면 앱과 함께 seonMap 을 켠다. 포트와 비밀번호는 spring.data.redis 설정을 따르고,
 * 그 설정이 다른 서버를 가리키면 켜지 않는다.
 */
@AutoConfiguration
@ConditionalOnClass(RedisConnectionFactory.class)
@ConditionalOnProperty(prefix = "seonmap", name = "enabled", havingValue = "true", matchIfMissing = true)
@Conditional(SeonMapAutoConfiguration.NotRemote.class)
public class SeonMapAutoConfiguration {

    private static final System.Logger LOGGER = System.getLogger("com.seonmap");
    private static final String SERVER_BEAN = "seonMapServer";
    private static final String PORT = "seonmap.port";
    private static final String REDIS_PORT = "spring.data.redis.port";
    private static final String REDIS_URL = "spring.data.redis.url";

    static final class NotRemote implements Condition {

        /** 이름을 조회하지 않고 글자만 본다. */
        private static final Pattern LOCAL = Pattern.compile(
                "localhost|127\\.[0-9.]+|\\[?(::1|0:0:0:0:0:0:0:1)]?|0\\.0\\.0\\.0", Pattern.CASE_INSENSITIVE);

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Environment env = context.getEnvironment();
            if ("true".equalsIgnoreCase(env.getProperty("seonmap.enabled"))
                    || StringUtils.hasText(env.getProperty("seonmap.host"))) {
                return true;
            }
            String server = redisServer(env);
            if (!StringUtils.hasText(server) || LOCAL.matcher(server).matches()) {
                return true;
            }
            LOGGER.log(Level.INFO, "spring.data.redis 가 다른 서버(" + server + ")를 가리켜 seonMap 을 켜지 않습니다. "
                    + "그래도 켜려면 seonmap.enabled=true 를 지정하세요");
            return false;
        }

        /** 클라이언트가 고르는 순서와 같다. 서버 여러 대의 설정이 있으면 url 과 host 를 보지 않는다. */
        private static String redisServer(Environment env) {
            if (StringUtils.hasText(env.getProperty("spring.data.redis.sentinel.master"))) {
                return "sentinel";
            }
            for (String kind : new String[]{"cluster", "masterreplica"}) {
                String nodes = "spring.data.redis." + kind + ".nodes";
                if (StringUtils.hasText(env.getProperty(nodes)) || StringUtils.hasText(env.getProperty(nodes + "[0]"))) {
                    return kind;
                }
            }
            String url = env.getProperty(REDIS_URL);
            if (!StringUtils.hasText(url)) {
                return env.getProperty("spring.data.redis.host");
            }
            try {
                return new URI(url).getHost();
            } catch (URISyntaxException e) {
                return null; // 비밀번호가 들어 있을 수 있어 로그에 남기지 않는다
            }
        }
    }

    @Bean(name = SERVER_BEAN, destroyMethod = "close")
    public SeonMapServer seonMapServer(Environment env) throws IOException {
        boolean persistent = env.getProperty("seonmap.persistence", Boolean.class, true);
        String file = env.getProperty("seonmap.file", "./data/seonmap.aof");
        return SeonMapServer.start(new SeonMapConfig(
                env.getProperty("seonmap.host", "127.0.0.1"),
                port(env),
                env.getProperty("seonmap.password", env.getProperty("spring.data.redis.password", "")),
                persistent ? Path.of(file) : null,
                env.getProperty("seonmap.max-clients", Integer.class, 1000),
                env.getProperty("seonmap.recover", Boolean.class, false)));
    }

    private static int port(Environment env) {
        return env.getProperty(PORT, Integer.class, env.getProperty(REDIS_PORT, Integer.class, 6379));
    }

    /** Redis 연결보다 먼저 켜지고 나중에 꺼지게 한다. */
    @Bean
    static BeanFactoryPostProcessor seonMapStartsBeforeRedisConnections(ConfigurableEnvironment env) {
        return factory -> {
            if (port(env) == 0) {
                chooseFreePort(env);
            }
            orderConnections(factory);
        };
    }

    /** 클라이언트도 같은 포트로 붙어야 하므로 연결 설정을 읽기 전에 골라 양쪽에 넣는다. */
    private static void chooseFreePort(ConfigurableEnvironment env) {
        if (StringUtils.hasText(env.getProperty(REDIS_URL))) {
            throw new IllegalStateException("spring.data.redis.url 이 있으면 클라이언트가 그 주소의 포트로 붙어 "
                    + "seonMap 이 빈 포트를 고를 수 없습니다. url 을 빼고 spring.data.redis.port=0 만 두거나, "
                    + "url 과 같은 포트를 seonmap.port 에 지정하세요");
        }
        try (ServerSocket free = new ServerSocket(0)) {
            int port = free.getLocalPort();
            env.getPropertySources().addFirst(
                    new MapPropertySource("seonMapFreePort", Map.of(PORT, port, REDIS_PORT, port)));
        } catch (IOException e) {
            throw new UncheckedIOException("seonMap 이 쓸 빈 포트를 찾지 못했습니다", e);
        }
    }

    private static void orderConnections(ConfigurableListableBeanFactory factory) {
        for (String name : factory.getBeanNamesForType(RedisConnectionFactory.class, true, false)) {
            String beanName = BeanFactoryUtils.transformedBeanName(name);
            if (factory.containsBeanDefinition(beanName)) {
                BeanDefinition definition = factory.getBeanDefinition(beanName);
                definition.setDependsOn(StringUtils.addStringToArray(definition.getDependsOn(), SERVER_BEAN));
            }
        }
    }
}
