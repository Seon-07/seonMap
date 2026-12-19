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
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Path;

/** 의존성만 추가하면 앱과 함께 seonMap 을 켠다. 포트와 비밀번호는 spring.data.redis 설정을 따른다. */
@AutoConfiguration
@ConditionalOnClass(RedisConnectionFactory.class)
@ConditionalOnProperty(prefix = "seonmap", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SeonMapAutoConfiguration {

    private static final String SERVER_BEAN = "seonMapServer";

    @Bean(name = SERVER_BEAN, destroyMethod = "close")
    public SeonMapServer seonMapServer(Environment env) throws IOException {
        int redisPort = env.getProperty("spring.data.redis.port", Integer.class, 6379);
        boolean persistent = env.getProperty("seonmap.persistence", Boolean.class, true);
        String file = env.getProperty("seonmap.file", "./data/seonmap.aof");
        return SeonMapServer.start(new SeonMapConfig(
                env.getProperty("seonmap.host", "127.0.0.1"),
                env.getProperty("seonmap.port", Integer.class, redisPort),
                env.getProperty("seonmap.password", env.getProperty("spring.data.redis.password", "")),
                persistent ? Path.of(file) : null,
                env.getProperty("seonmap.max-clients", Integer.class, 1000)));
    }

    /** Redis 연결보다 먼저 켜지고 나중에 꺼지게 한다. */
    @Bean
    static BeanFactoryPostProcessor seonMapStartsBeforeRedisConnections() {
        return SeonMapAutoConfiguration::orderConnections;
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
