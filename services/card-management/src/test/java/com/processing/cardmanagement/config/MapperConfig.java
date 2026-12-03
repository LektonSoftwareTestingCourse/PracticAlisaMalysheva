package com.processing.cardmanagement.config;

import com.processing.cardmanagement.mappers.CardPersistenceMapper;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;

/**
 * Тестовая конфигурация для интеграционных тестов: регистрирует только
 * MapStruct-маппер {@link CardPersistenceMapper}, не подтягивая остальные
 * мапперы пакета, которые требуют лишних бинов, отсутствующих в срезе
 * {@code @DataJpaTest}.
 */
@Configuration
@ComponentScan(
        basePackages = "com.processing.cardmanagement.mappers",
        useDefaultFilters = false,
        includeFilters = @ComponentScan.Filter(
                type = FilterType.ASSIGNABLE_TYPE,
                classes = CardPersistenceMapper.class
        )
)
public class MapperConfig {
}
