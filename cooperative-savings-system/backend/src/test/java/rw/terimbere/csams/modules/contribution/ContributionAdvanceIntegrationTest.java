package rw.terimbere.csams.modules.contribution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import rw.terimbere.csams.testsupport.SchemeFixtures;
import rw.terimbere.csams.testsupport.SchemeFixtures.Scheme;

/**
 * A month paid above what it needs (the monthly contribution here is 1,000): the extra is held for the member as an
 * advance, never as that month's contribution, and pays the following month(s).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ContributionAdvanceIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;

    private SchemeFixtures fixtures;
    private Scheme scheme;
    private UUID member;

    @BeforeEach
    void setUp() throws Exception {
        fixtures = new SchemeFixtures(mockMvc, objectMapper, jdbc);
        scheme = fixtures.scheme("ACCUMULATING");
        member = scheme.memberA().id();
        // one share: the monthly contribution is 1,000
        jdbc.update("update cooperative_memberships set share_count = 1 where cooperative_id = ? and user_id = ?", scheme.id(), member);
    }

    @Test
    void theExtraIsHeldAndPaysTheFollowingMonths() throws Exception {
        save(2026, 3, "2500")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].paidAmount").value(1000.0))
                .andExpect(jsonPath("$.data[0].status").value("PAID"))
                .andExpect(jsonPath("$.data[0].advanceCarriedForward").value(1500.0));

        assertThat(paid(2026, 4)).as("April fully paid by the advance").isEqualByComparingTo("1000");
        assertThat(statusOf(2026, 4)).isEqualTo("PAID");
        assertThat(paid(2026, 5)).as("the rest goes to May").isEqualByComparingTo("500");
        assertThat(statusOf(2026, 5)).isEqualTo("PARTIALLY_PAID");

        // the ledger: March is a 1,000 contribution, the extra is member credit, and it became April's and May's
        assertThat(ledger("REGULAR_CONTRIBUTION")).isEqualByComparingTo("2500");
        assertThat(ledger("MEMBER_CREDIT_RECEIVED")).isEqualByComparingTo("1500");
        assertThat(ledgerDebit("MEMBER_CREDIT_APPLIED")).isEqualByComparingTo("1500");

        // April's grid shows what came from the advance; the officer cannot record less than that
        mockMvc.perform(get("/api/v1/cooperatives/" + scheme.id() + "/contributions/period")
                        .header("Authorization", "Bearer " + fixtures.superAdminToken())
                        .param("year", "2026")
                        .param("month", "4"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.memberUserId=='" + member + "')].advanceBroughtForward").value(1000.0));
        save(2026, 4, "400").andExpect(status().is4xxClientError());

    }

    @Test
    void correctingTheMonthTheExtraWasPaidInTakesItBackFromTheLaterMonths() throws Exception {
        // a typo: 7,000 instead of 1,000 pays April to September
        save(2026, 3, "7000").andExpect(status().isOk());
        assertThat(paid(2026, 9)).isEqualByComparingTo("1000");

        // corrected to 2,500: only April and half of May stay paid by the advance
        save(2026, 3, "2500")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].advanceCarriedForward").value(1500.0));
        assertThat(paid(2026, 4)).isEqualByComparingTo("1000");
        assertThat(paid(2026, 5)).isEqualByComparingTo("500");
        assertThat(paid(2026, 6)).isEqualByComparingTo("0");
        assertThat(paid(2026, 9)).isEqualByComparingTo("0");
        assertThat(statusOf(2026, 6)).isEqualTo("PENDING");

        // corrected to exactly the month: nothing is carried any more
        save(2026, 3, "1000").andExpect(status().isOk());
        assertThat(paid(2026, 4)).isEqualByComparingTo("0");
        assertThat(paid(2026, 5)).isEqualByComparingTo("0");
        assertThat(ledger("REGULAR_CONTRIBUTION")).as("only March's 1,000 is a contribution").isEqualByComparingTo("1000");
        assertThat(jdbc.queryForObject(
                        "select coalesce(sum(case when entry_type in ('RECEIVED','APPLY_REVERSED') then amount else -amount end), 0)"
                                + " from member_credit_entries where cooperative_id = ? and member_user_id = ?",
                        BigDecimal.class, scheme.id(), member))
                .as("nothing left held for the member")
                .isEqualByComparingTo("0");
    }

    @Test
    void theMemberThenPaysOnlyWhatIsLeftOfTheNextMonth() throws Exception {
        save(2026, 3, "1200").andExpect(status().isOk());
        assertThat(paid(2026, 4)).isEqualByComparingTo("200");

        // in April the member pays the remaining 800: the officer records April's total, 1,000
        save(2026, 4, "1000")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].status").value("PAID"))
                .andExpect(jsonPath("$.data[0].advanceBroughtForward").value(200.0));
        assertThat(ledger("MEMBER_CREDIT_RECEIVED")).isEqualByComparingTo("200");
        assertThat(ledger("REGULAR_CONTRIBUTION")).isEqualByComparingTo("2000");
    }

    @Test
    void monthsAlreadyPaidAreSkippedAndTheExtraGoesToTheNextOneThatNeedsMoney() throws Exception {
        save(2026, 4, "1000").andExpect(status().isOk());
        save(2026, 5, "1000").andExpect(status().isOk());
        // April and May are paid: March's extra goes to the first month that still needs money (June)
        save(2026, 3, "1300").andExpect(status().isOk());
        assertThat(paid(2026, 6)).isEqualByComparingTo("300");
        assertThat(paid(2026, 3)).isEqualByComparingTo("1000");
    }

    // ------------------------------------------------------------------ helpers

    private ResultActions save(int year, int month, String paid) throws Exception {
        return mockMvc.perform(put("/api/v1/cooperatives/" + scheme.id() + "/contributions/period")
                .header("Authorization", "Bearer " + fixtures.superAdminToken())
                .param("year", String.valueOf(year))
                .param("month", String.valueOf(month))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"lines":[{"memberUserId":"%s","paidAmount":%s,"paymentDate":"2026-03-05","paymentReference":"REF-%d-%d"}]}
                        """.formatted(member, paid, year, month)));
    }

    private BigDecimal paid(int year, int month) {
        return jdbc.queryForObject(
                "select paid_amount from contributions where cooperative_id = ? and member_user_id = ? and \"year\" = ? and \"month\" = ?",
                BigDecimal.class, scheme.id(), member, year, month);
    }

    private String statusOf(int year, int month) {
        return jdbc.queryForObject(
                "select status from contributions where cooperative_id = ? and member_user_id = ? and \"year\" = ? and \"month\" = ?",
                String.class, scheme.id(), member, year, month);
    }

    /** Net credit of the approved entries of one type (reversals included). */
    private BigDecimal ledger(String type) {
        return jdbc.queryForObject(
                "select coalesce(sum(credit_amount - debit_amount), 0) from financial_ledger where cooperative_id = ?"
                        + " and transaction_type in (?, ?) and status = 'APPROVED'",
                BigDecimal.class, scheme.id(), type, type.equals("MEMBER_CREDIT_RECEIVED") ? "MEMBER_CREDIT_REVERSED" : type);
    }

    private BigDecimal ledgerDebit(String type) {
        return jdbc.queryForObject(
                "select coalesce(sum(debit_amount), 0) from financial_ledger where cooperative_id = ? and transaction_type = ?"
                        + " and status = 'APPROVED'",
                BigDecimal.class, scheme.id(), type);
    }
}
