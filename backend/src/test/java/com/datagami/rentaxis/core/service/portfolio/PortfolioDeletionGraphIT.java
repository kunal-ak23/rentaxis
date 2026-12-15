package com.datagami.rentaxis.core.service.portfolio;

import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The live schema against {@link PortfolioDeletionGraph}: every foreign key to
 * {@code properties}, {@code buildings} or {@code units}, and every column named
 * like a property/building/unit pointer, must be classified (delete, cascade,
 * detach or block) — and nothing classified may have disappeared. A new table that
 * names a property fails here until the safe delete knows what to do with it.
 */
@SpringBootTest
class PortfolioDeletionGraphIT extends AbstractPostgresIT {

    @Autowired JdbcTemplate jdbc;

    @Test
    void everyPointerAtAPropertyBuildingOrUnitIsClassified() {
        Set<String> live = new TreeSet<>(jdbc.queryForList("""
                select c.conrelid::regclass::text || '.' || a.attname
                from pg_constraint c
                join pg_attribute a on a.attrelid = c.conrelid and a.attnum = any(c.conkey)
                where c.contype = 'f'
                  and c.confrelid::regclass::text in ('properties', 'buildings', 'units')
                  and a.attname <> 'tenant_id'
                """, String.class));
        live.addAll(jdbc.queryForList("""
                select table_name || '.' || column_name from information_schema.columns
                where table_schema = current_schema()
                  and column_name ~ '(property|building|unit)_ids?$'
                """, String.class));

        Set<String> unclassified = new TreeSet<>(live);
        unclassified.removeAll(PortfolioDeletionGraph.RULES.keySet());
        assertThat(unclassified)
                .as("columns pointing at a property/building/unit that PortfolioDeletionGraph does not classify")
                .isEmpty();

        Set<String> stale = new TreeSet<>(PortfolioDeletionGraph.RULES.keySet());
        stale.removeAll(live);
        assertThat(stale).as("PortfolioDeletionGraph entries no longer in the schema").isEmpty();
    }

    /** The CASCADE / DETACH entries rely on the database doing it: the FK must say so. */
    @Test
    void cascadeAndDetachEntriesMatchTheirForeignKeys() {
        for (var e : PortfolioDeletionGraph.RULES.entrySet()) {
            var h = e.getValue().handling();
            if (h != PortfolioDeletionGraph.Handling.CASCADE && h != PortfolioDeletionGraph.Handling.DETACH) continue;
            String[] tc = e.getKey().split("\\.");
            var actions = jdbc.queryForList("""
                    select c.confdeltype::text from pg_constraint c
                    join pg_attribute a on a.attrelid = c.conrelid and a.attnum = any(c.conkey)
                    where c.contype = 'f' and c.conrelid::regclass::text = ? and a.attname = ?
                      and c.confrelid::regclass::text in ('properties', 'buildings', 'units')
                    """, String.class, tc[0], tc[1]);
            if (h == PortfolioDeletionGraph.Handling.CASCADE) {
                assertThat(actions).as(e.getKey() + " ON DELETE").containsExactly("c");
            } else if (!actions.isEmpty()) {
                // A DETACH with a FK must be ON DELETE SET NULL; one without a FK is nulled by the service.
                assertThat(actions).as(e.getKey() + " ON DELETE").containsOnly("n");
            }
        }
    }
}
