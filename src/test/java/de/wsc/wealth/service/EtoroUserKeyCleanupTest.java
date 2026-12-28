package de.wsc.wealth.service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static org.assertj.core.api.Assertions.assertThat;

class EtoroUserKeyCleanupTest {

    @Test
    void run_dropsTheStoredUserKeyAndKeepsTheRest() {
        EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).build();
        try {
            JdbcTemplate jdbc = new JdbcTemplate(db);
            jdbc.execute("CREATE TABLE etoro_config (api_key VARCHAR(20), user_key VARCHAR(20) NOT NULL)");
            jdbc.execute("INSERT INTO etoro_config VALUES ('public', 'private')");
            EtoroUserKeyCleanup cleanup = new EtoroUserKeyCleanup(jdbc);

            cleanup.run(new DefaultApplicationArguments());
            cleanup.run(new DefaultApplicationArguments());

            assertThat(jdbc.queryForMap("SELECT * FROM etoro_config")).containsOnlyKeys("API_KEY")
                .containsValue("public");
        } finally {
            db.shutdown();
        }
    }
}
