package com.dacon.core.chat;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** LLM 답변이 준 근거·slot 밖의 숫자를 쓰지 않았는지 검사한다. */
final class GroundedAnswerValidator {
  private static final Pattern SLOT = Pattern.compile("\\{\\{([A-Z_]+)}}");
  private static final Pattern QUANTITY =
      Pattern.compile("[0-9일이삼사오육칠팔구십백천만억조](?:[0-9.,일이삼사오육칠팔구십백천만억조])*");
  // 공백 뒤 단위는 개월·년처럼 오탐이 적은 것만 허용한다. `이 원칙`의 `원`은 잡지 않는다.
  private static final Pattern UNIT_AFTER = Pattern.compile("^(?:원|%|\\s?(?:개월|년|세|살|퍼센트|%))");
  private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+");
  private static final String HANGUL_DIGITS = "일이삼사오육칠팔구";
  private static final String SMALL_UNITS = "십백천";
  private static final String BIG_UNITS = "만억조";

  private GroundedAnswerValidator() {}

  /** 검증 실패 사유. 통과하면 빈 값이다. */
  static Optional<String> validate(
      String text, List<String> citations, Map<String, String> evidence, Set<String> allowedSlots) {
    if (text == null || text.isBlank()) {
      return Optional.of("EMPTY_TEXT");
    }
    if (!evidence.keySet().containsAll(citations)) {
      return Optional.of("UNKNOWN_CITATION");
    }
    Matcher slot = SLOT.matcher(text);
    while (slot.find()) {
      if (!allowedSlots.contains(slot.group(1))) {
        return Optional.of("UNKNOWN_SLOT");
      }
    }
    Set<BigDecimal> allowed = new HashSet<>();
    for (String id : citations) {
      allowed.addAll(quantities(evidence.get(id)));
    }
    for (BigDecimal value : quantities(SLOT.matcher(text).replaceAll(" "))) {
      if (!allowed.contains(value)) {
        return Optional.of("UNGROUNDED_NUMBER");
      }
    }
    return Optional.empty();
  }

  /** 외부 전송 전 사용자 입력에서 수량·이메일·전화번호를 지운다. */
  static String mask(String message) {
    String normalized = EMAIL.matcher(normalize(message)).replaceAll("[이메일]");
    StringBuilder out = new StringBuilder();
    int last = 0;
    for (Span span : spans(normalized)) {
      out.append(normalized, last, span.start()).append("[숫자]");
      last = span.end();
    }
    return out.append(normalized.substring(last)).toString();
  }

  static List<BigDecimal> quantities(String text) {
    String normalized = normalize(text);
    List<BigDecimal> values = new ArrayList<>();
    for (Span span : spans(normalized)) {
      String run = normalized.substring(span.start(), span.end());
      if (run.chars().filter(ch -> ch == '.').count() > 1) {
        // 2026.09.01 같은 날짜는 부분마다 따로 검사한다.
        for (String part : run.split("\\.")) {
          parse(part).ifPresent(values::add);
        }
      } else {
        parse(run).ifPresent(values::add);
      }
    }
    return values;
  }

  private static List<Span> spans(String text) {
    List<Span> spans = new ArrayList<>();
    Matcher matcher = QUANTITY.matcher(text);
    while (matcher.find()) {
      String run = trimTrailingPunctuation(matcher.group());
      int end = matcher.start() + run.length();
      if (!run.isEmpty() && isQuantity(run, text.substring(end))) {
        spans.add(new Span(matcher.start(), end));
      }
    }
    return spans;
  }

  private static boolean isQuantity(String run, String after) {
    if (run.chars().anyMatch(Character::isDigit)) {
      return true;
    }
    // 순수 한글 수사는 단위 글자로 끝나거나 뒤에 단위가 올 때만 수량이다(`이사`, `만기`, `조건` 제외).
    char last = run.charAt(run.length() - 1);
    boolean endsWithUnit = SMALL_UNITS.indexOf(last) >= 0 || BIG_UNITS.indexOf(last) >= 0;
    boolean unitFollows = UNIT_AFTER.matcher(after).find();
    return (endsWithUnit && run.length() >= 2) || unitFollows;
  }

  private static Optional<BigDecimal> parse(String run) {
    BigDecimal total = BigDecimal.ZERO;
    BigDecimal section = BigDecimal.ZERO;
    BigDecimal current = null;
    int index = 0;
    while (index < run.length()) {
      char ch = run.charAt(index);
      if (Character.isDigit(ch)) {
        int end = index;
        while (end < run.length()
            && (Character.isDigit(run.charAt(end))
                || run.charAt(end) == ','
                || run.charAt(end) == '.')) {
          end++;
        }
        try {
          current = new BigDecimal(run.substring(index, end).replace(",", ""));
        } catch (NumberFormatException exception) {
          return Optional.empty();
        }
        index = end;
        continue;
      }
      int digit = HANGUL_DIGITS.indexOf(ch);
      int small = SMALL_UNITS.indexOf(ch);
      int big = BIG_UNITS.indexOf(ch);
      if (digit >= 0) {
        current = BigDecimal.valueOf(digit + 1L);
      } else if (small >= 0) {
        BigDecimal unit = BigDecimal.TEN.pow(small + 1);
        section = section.add((current == null ? BigDecimal.ONE : current).multiply(unit));
        current = null;
      } else if (big >= 0) {
        BigDecimal unit = BigDecimal.TEN.pow(4 * (big + 1));
        BigDecimal group = section.add(current == null ? BigDecimal.ZERO : current);
        total = total.add((group.signum() == 0 ? BigDecimal.ONE : group).multiply(unit));
        section = BigDecimal.ZERO;
        current = null;
      }
      index++;
    }
    BigDecimal value = total.add(section).add(current == null ? BigDecimal.ZERO : current);
    return Optional.of(value.stripTrailingZeros());
  }

  private static String trimTrailingPunctuation(String run) {
    int end = run.length();
    while (end > 0 && (run.charAt(end - 1) == '.' || run.charAt(end - 1) == ',')) {
      end--;
    }
    return run.substring(0, end);
  }

  private static String normalize(String text) {
    return text == null ? "" : Normalizer.normalize(text, Normalizer.Form.NFKC);
  }

  private record Span(int start, int end) {}
}
