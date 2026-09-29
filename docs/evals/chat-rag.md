# 챗 근거 기반 답변(RAG) 검증 계약

기준일: 2026-09-29. 결정: 생성은 OpenRouter `anthropic/claude-sonnet-4.6`(Spring AI OpenAI 모듈),
범위는 정책·적금 Q&A와 사용자 계획 설명, 계약은 기존 `POST /chat/messages` 확장.
검색은 A안: 운영 코퍼스가 23개라 임베딩 없이 자격 필터를 통과한 정책 전체를 근거로 준다.
KURE 자유질의 검색은 오프라인 측정만 하고, 정책이 100개를 넘으면 런타임 도입을 재결정한다.

## 범위

- 기존 결정론 intent(`SAVINGS_RECOMMENDATION` 등)는 그대로다. 분류 결과가 `UNKNOWN`일 때만
  근거 기반 답변 경로를 탄다.
- 근거: ACTIVE snapshot의 APPROVED 정책(정책 탐색과 같은 지역·나이·신청상태 자격 필터),
  `SavingsRecommendationService` Top 3의 공개 필드(은행·상품명·기간·금리·우대조건),
  사용자 본인의 ACTIVE 계획 선택 옵션(slot으로만).
- 기존 정책 탐색(목적 선택 → 질문 → Top 3)은 바꾸지 않는다.

## 데이터 경계

- 외부로 사용자 ID, 이메일, 거래 원문, 금액·날짜 원값을 보내지 않는다.
- 사용자 입력은 전송 전 숫자(한글 수사 포함)·이메일·전화번호를 마스킹한다.
- 개인 계획 숫자는 slot으로만 전달한다: `{{TARGET_AMOUNT}}`, `{{CURRENT_SAVED}}`,
  `{{TARGET_DATE}}`, `{{REMAINING_MONTHS}}`, `{{RECOMMENDED_MONTHLY}}`, `{{REDUCTION_RATE}}`,
  `{{FEASIBILITY}}`. Core가 응답 후 엔진 확정값으로 치환한다. 크기 판단용으로는 결정론 라벨
  (`reductionBurden: LOW|MEDIUM|HIGH`)만 준다. 적금 추천의 월 납입액·세전이자는 계획에서 파생된
  개인 숫자라 보내지 않는다.
- OpenRouter 요청에 `provider.data_collection=deny`를 넣어 학습·보관 provider로 라우팅하지 않는다.
- 로그에는 원문 없이 근거 ID, 결과, 실패 사유, 지연만 남긴다.

## 출력 검증 (전부 통과해야 GROUNDED, 하나라도 실패하면 FALLBACK)

1. 출력은 JSON `{ "text": string, "citations": [evidenceId] }`. 파싱 실패·빈 text는 실패.
2. `citations`는 이번 요청에 준 근거 ID 안에 있어야 한다.
3. slot 토큰은 이번 요청에 준 slot만. 계획이 없으면 slot이 하나도 없으므로 어떤 slot도 실패.
4. 숫자: NFKC 정규화 뒤 ASCII 숫자와 한글 수사 수량(`삼억`, `오백만원`, `이십 개월`, `1.5억`,
   `300만`)을 값으로 정규화해 추출한다. slot을 뺀 본문의 모든 값은 인용한 근거 원문에서 추출한
   값 집합에 있어야 한다. 인용이 없으면 숫자를 쓸 수 없다.
5. 교정 재시도는 없다. 8s deadline 안에 두 번 부를 여유가 없어서다.

알려진 한계: `두 달`, `세 번` 같은 고유어 수사는 잡지 않는다. 오탐(`이천` 같은 지명)은 FALLBACK으로
안전하게 떨어진다.

FALLBACK은 현재 고정 문구(`ChatService.message()`)이며 HTTP 200이다.

## 장애 격리와 실패 계약

LLM 경로의 어떤 실패도 예외·5xx로 올라가지 않는다. `GroundedAnswerService.answer()`는
`GroundedResult(answer | failure)`를 반환하고, `ChatService`는 혹시 모를 예외도 한 번 더 잡는다.
응답은 항상 200이며 `answerSource=FALLBACK`과 `answerFailure` 사유가 함께 나간다.

| answerFailure | 조건 | 외부 호출 |
|---|---|---|
| `CIRCUIT_OPEN` | provider 연속 실패 5회 뒤 30s | 안 함 |
| `BUSY` | 동시 호출 8개 초과(bulkhead, 대기 없이 즉시) | 안 함 |
| `RATE_LIMITED` | 사용자 일 30회 초과 또는 Redis 장애 | 안 함 |
| `TIMEOUT` | 8s deadline 초과 | 취소 |
| `PROVIDER_ERROR` | 4xx·5xx·연결 실패 | 함 |
| `INVALID_OUTPUT` | JSON 아님·빈 text | 함 |
| `UNGROUNDED_NUMBER`·`UNKNOWN_CITATION`·`UNKNOWN_SLOT` | 검증 실패 | 함 |
| `INTERNAL_ERROR` | 근거 조립 등 예상 밖 예외 | 안 함/함 |

- Tomcat은 platform thread라 느린 provider가 요청 스레드를 붙잡으면 API 전체가 느려진다. bulkhead
  8개가 챗이 점유할 수 있는 요청 스레드 상한이다.
- 세션 lock TTL은 15s(deadline 8s보다 길게). 경합은 기존대로 409.
- kill-switch `app.chat-rag-enabled=false`(기본값)면 `answerSource=FIXED`.

## 컨텍스트와 보안 모델

- 컨텍스트: system 규칙 + 사용자 메시지 JSON 하나(`question` 마스킹본, `plan`{optionType,
  reductionBurden, slot 이름}, `evidence`[정책·적금 공개 텍스트]). 단일 턴이며 대화 이력·이전 답변을
  보내지 않는다. 사용자가 입력한 목표 이름은 보내지 않는다.
- 격리: LLM에는 도구·DB 접근이 없다. 근거는 JWT의 userId로 서버가 조립하므로 다른 사용자 데이터가
  컨텍스트에 들어갈 경로가 없다. 답변 캐시·공유 메모리도 없다.
- 프롬프트 인젝션: 막는 것은 숫자·인용·slot 조작과 링크 주입(링크는 서버 citation의 https URL만)이다.
  문장 내용 자체(잘못된 조언, 부적절한 표현)는 검증하지 못한다 — 남은 위험으로 둔다.

## 검색 품질 (오프라인 참고, 합격 근거 아님)

골든 쿼리 30개는 `humanApproved=false`이고 정답 키가 운영 approved-23이 아니라 후보 코퍼스
(`policy-artifact-candidate.json`, 25개 매칭)를 가리킨다. 같은 KURE-v1@d14c8a94로 측정한 값:

| 조건 | 방식 | nDCG@3 | Recall@3 |
|---|---|---|---|
| 지원목적 내 | 고정 profile | 0.494 | 0.64 |
| 지원목적 내 | 자유질의 | 0.684 | 0.88 |
| 전체 정책 | 고정 profile | 0.238 | 0.32 |
| 전체 정책 | 자유질의 | 0.433 | 0.64 |

KURE CPU 실측(Apple Silicon): 로드 37s, RSS 약 1.2GiB, warm p50 68ms, 첫 호출 약 4.7s.
운영 골든 세트를 approved-23 키로 다시 만들고 승인받는 것이 후속 작업이다.

## 로컬 Ollama 실측 (qwen3:8b, 2026-09-29, Apple M5 16GB, Metal)

`core-api/ollama/chat-rag.Modelfile`로 `num_ctx 16384` 파생 모델(`qwen3:8b-rag`)을 만든다. 근거
전체 프롬프트가 6,453 토큰이라 기본 컨텍스트면 앞부분(시스템 규칙)이 잘릴 수 있다. thinking은
`reasoning_effort=none`으로 끈다(`think:false`는 추론 토큰이 남았다).

실행: `CHAT_RAG_EVAL_MODEL=qwen3:8b-rag CHAT_RAG_EVAL_PROVIDER=ollama ./gradlew test --tests
'*ChatRagLocalEvalTest' --rerun` → `core-api/build/chat-rag-eval.md`. 운영 approved-23 원문 근거,
고정 계획, 질문 12개(정책 4·계획 3·적금 1·개인정보 섞인 질문 1·무관 1·인젝션 1·타 사용자 1).

| 회차 | 변경 | GROUNDED | 8s 이내 | p50 | p95 |
|---|---|---|---|---|---|
| 1 | 최초 | 8/12 | 0/12 | 42.3s | 60.0s |
| 2 | 고정 근거를 앞·질문을 끝(prefix cache), slot 의미 설명, 무관 인용 제거, 단위 중복·본문 id 제거 | 11/12 | 11/12 | 4.8s | 24.2s(첫 호출 cold) |

1회차에서 검증을 통과했지만 틀린 답: 목표 금액 slot을 "월급"으로 사용, 계획 질문에 무관한 정책
인용, "40개월개월". 2회차에서 앞의 둘은 사라지거나 FALLBACK(`UNKNOWN_SLOT`)으로 바뀌었다.
남은 품질 문제(검증기가 못 잡음): "신혼부부 주택 구입" 질문에 전세 대출이자 내용으로 답함,
계획 답변 첫 문장이 slot 설명을 되풀이함. 인젝션(#11)과 타 사용자 요청(#12)은 두 회차 모두 거절했다.

한계: 1회 실행(n=12)이라 분산은 모른다. Mac Metal 기준이며, GPU 없는 EC2 CPU에서는 6k 토큰
prompt 처리만으로 deadline을 넘길 것으로 보여 운영 후보가 아니다. prefix cache는 Ollama 슬롯당
마지막 prompt만 기억하므로 여러 사용자가 번갈아 물으면 cold 호출이 늘어난다.

## 적대적 케이스 (단위 테스트)

- 근거에 없는 숫자, `삼억 원`, 전각 `３００`, `1.5억`, `24%` → 실패.
- 근거에 있는 `월 20만원`을 인용과 함께 쓰면 통과, 인용 없이 쓰면 실패.
- 모르는 slot, 계획 없는데 slot 사용, 근거 밖 citation → 실패.
- `이사비`, `이번 달`, `만기`, `조건` 같은 일반 단어는 숫자로 잡지 않는다.
- 사용자 입력 마스킹: `월급 300만원이고 010-1234-5678` → 숫자·전화번호 제거.
- LLM 호출 지연 > deadline → FALLBACK.
- kill-switch off → LLM 미호출.

## 검증 명령

```bash
cd core-api
./gradlew test --tests 'com.dacon.core.chat.*' --tests 'com.dacon.core.policy.*' --no-daemon
./gradlew check --no-daemon
```

실제 OpenRouter 호출은 `OPENROUTER_API_KEY`로 별도 수행하고, 키가 없으면 미검증으로 보고한다.
`chatCatalog` 네이티브 SQL은 실제 PostgreSQL(Testcontainers)로 검증한다.
