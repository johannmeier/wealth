package de.wsc.wealth.template;

import de.wsc.wealth.domain.Account;
import de.wsc.wealth.domain.Depot;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Evaluates the ownership hint conditions exactly as written in the templates. */
class OwnershipHintExpressionTest {

    private static final Pattern CONDITION = Pattern.compile("th:if=\"\\$\\{([^\"]*ownershipShare[^\"]*)}\"");

    @ParameterizedTest
    @CsvSource({"accounts/balances", "depots/positions", "depots/quantities"})
    void hintIsShownOnlyForPartialOwnership(String template) throws IOException {
        String html;
        try (var in = getClass().getResourceAsStream("/templates/" + template + ".html")) {
            html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Matcher matcher = CONDITION.matcher(html);
        assertThat(matcher.find()).isTrue();
        var expression = new SpelExpressionParser().parseExpression(matcher.group(1));

        assertThat(evaluate(expression, new BigDecimal("50.00"))).isTrue();
        assertThat(evaluate(expression, new BigDecimal("100.00"))).isFalse();
        assertThat(evaluate(expression, null)).isFalse();
    }

    private Boolean evaluate(org.springframework.expression.Expression expression, BigDecimal share) {
        Account account = new Account();
        account.setOwnershipShare(share);
        Depot depot = new Depot();
        depot.setOwnershipShare(share);
        var context = new StandardEvaluationContext(Map.of("account", account, "depot", depot));
        context.addPropertyAccessor(new org.springframework.context.expression.MapAccessor());
        return expression.getValue(context, Boolean.class);
    }
}
