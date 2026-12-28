package de.wsc.wealth.service;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Removes the User Key column, and with it any stored private key, from databases created while the key
 * was still persisted. Hibernate's schema update never drops columns.
 */
@Component
public class EtoroUserKeyCleanup implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    public EtoroUserKeyCleanup(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        jdbcTemplate.execute("ALTER TABLE etoro_config DROP COLUMN IF EXISTS user_key");
    }
}
