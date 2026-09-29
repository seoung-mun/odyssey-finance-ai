package com.dacon.core.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GroundedAnswerValidatorTest {
  private static final Map<String, String> EVIDENCE =
      Map.of(
          "P1", "청년 월세 지원: 월 20만원, 최대 12개월. 신청 2026.09.01~2026.12.31",
          "S1", "OO은행 청년적금 24개월 기본 3.5% 최고 4.2%");
  private static final Set<String> SLOTS = Set.of("TARGET_AMOUNT", "RECOMMENDED_MONTHLY");

  private String reason(String text, List<String> citations) {
    return GroundedAnswerValidator.validate(text, citations, EVIDENCE, SLOTS).orElse("OK");
  }

  @Test
  void citedEvidenceNumbersAndSlotsPass() {
    assertThat(reason("월 20만원을 최대 12개월 받을 수 있어요. 목표는 {{TARGET_AMOUNT}}입니다.", List.of("P1")))
        .isEqualTo("OK");
    assertThat(reason("기본 3.5%, 최고 4.2% 금리예요.", List.of("S1"))).isEqualTo("OK");
    assertThat(reason("신청은 2026.12.31까지예요.", List.of("P1"))).isEqualTo("OK");
  }

  @Test
  void numbersOutsideCitedEvidenceFail() {
    assertThat(reason("월 20만원을 받을 수 있어요.", List.of())).isEqualTo("UNGROUNDED_NUMBER");
    assertThat(reason("목표는 삼억 원이에요.", List.of("P1"))).isEqualTo("UNGROUNDED_NUMBER");
    assertThat(reason("월 ３００만원이 필요해요.", List.of("P1"))).isEqualTo("UNGROUNDED_NUMBER");
    assertThat(reason("1.5억이 필요해요.", List.of("P1"))).isEqualTo("UNGROUNDED_NUMBER");
    assertThat(reason("지출을 24% 줄여야 해요.", List.of("P1"))).isEqualTo("UNGROUNDED_NUMBER");
    assertThat(reason("이십 개월 남았어요.", List.of("P1"))).isEqualTo("UNGROUNDED_NUMBER");
    assertThat(reason("신청은 2027.01.01까지예요.", List.of("P1"))).isEqualTo("UNGROUNDED_NUMBER");
  }

  @Test
  void slotsAndCitationsAreBounded() {
    assertThat(reason("{{INCOME}}을 기준으로", List.of())).isEqualTo("UNKNOWN_SLOT");
    assertThat(reason("정책이 있어요.", List.of("P9"))).isEqualTo("UNKNOWN_CITATION");
    assertThat(reason(" ", List.of())).isEqualTo("EMPTY_TEXT");
    assertThat(GroundedAnswerValidator.validate("{{TARGET_AMOUNT}}", List.of(), EVIDENCE, Set.of()))
        .contains("UNKNOWN_SLOT");
  }

  @Test
  void ordinaryWordsAreNotQuantities() {
    assertThat(GroundedAnswerValidator.quantities("이사비 지원, 이번 달 만기 조건 확인, 백화점 지원")).isEmpty();
  }

  @Test
  void parsesKoreanQuantities() {
    assertThat(GroundedAnswerValidator.quantities("삼억오천만원 300만 1.5억 이십 개월"))
        .containsExactly(
            new BigDecimal("350000000").stripTrailingZeros(),
            new BigDecimal("3000000").stripTrailingZeros(),
            new BigDecimal("150000000").stripTrailingZeros(),
            new BigDecimal("20").stripTrailingZeros());
  }

  @Test
  void masksUserNumbersAndContacts() {
    String masked = GroundedAnswerValidator.mask("월급 300만원이고 삼억 모아야 해요 a.b@c.com 010-1234-5678");
    assertThat(masked).doesNotContainPattern("[0-9]").doesNotContain("삼억").doesNotContain("@");
    assertThat(masked).contains("월급").contains("모아야");
  }
}
