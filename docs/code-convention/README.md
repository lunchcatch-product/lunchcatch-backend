# 코드 관용과 패턴

이 디렉터리는 코드 작성과 리뷰에 적용하는 관용과 패턴을 정의한다. 코드를 작성할 때는 해당 주제의 판정 기준을 읽고, 규칙의 이유나 적용 맥락이 필요하면 근거 문서를 함께 읽는다.

**[코드 리뷰 기준](../CODEREVIEW.md)은 PR이 바꾼 파일 경로별로 적용할 문서를 지정한다.** 리뷰는 그 표에서 적용할 기준을 찾는다. 이 디렉터리에 문서를 추가하거나 이름을 바꾸면 코드 리뷰 기준의 표도 함께 고친다.

## 짝으로 읽는다

각 주제는 판정 기준과 근거 문서로 나뉜다. `*-guideline.md`는 리뷰에서 준수 여부를 확인하는 기준을 정의한다. `*-rationale.md`는 기준을 정한 이유를 설명하며, 적용 여부가 모호하거나 기준을 바꾸려 할 때 참고한다.

| 주제 | 판정 기준 | 근거 | 규칙 번호 |
|---|---|---|---|
| API 설계 | [api-design-guideline](./api-design-guideline.md) | [rationale](./api-design-rationale.md) | `API-` |
| 엔티티 작성 | [entity-creation-guideline](./entity-creation-guideline.md) | [rationale](./entity-creation-rationale.md) | `EC-` |
| 도메인 경계 | [domain-boundary-guideline](./domain-boundary-guideline.md) | [rationale](./domain-boundary-rationale.md) | `DPB-` |
| JPA 연관 관계 | [jpa-association-guideline](./jpa-association-guideline.md) | [rationale](./jpa-association-rationale.md) | `AGG-` |
| 이펙티브 자바 | [effective-java-guideline](./effective-java-guideline.md) | [rationale](./effective-java-rationale.md) | `EJ-` |
| 빌드 게이트 | [build-gate-guideline](./build-gate-guideline.md) | [rationale](./build-gate-rationale.md) | `BLD-` |
| 로깅 (이 저장소 적용편) | [logging-project-guideline](./logging-project-guideline.md) | [rationale](./logging-project-rationale.md) | `LOG-`, `OBS-` |

응답과 예외 처리 흐름은 별도의 근거 문서 없이 한 문서에서 설명한다.

| 문서 | 담는 것 |
|---|---|
| [response-exception-flow](./response-exception-flow.md) | 응답 형식과 예외가 컨트롤러에서 핸들러로 전달되는 과정을 설명한다 |

## 규칙 번호를 쓰는 이유

기준마다 `API-2-03` 처럼 번호가 붙어 있다. 리뷰 댓글과 PR 본문, 이슈에서 그 번호로 가리키면 어느 기준인지가 한 번에 정해진다. 문장을 옮겨 적으면 원문과 어긋나므로 번호로 가리킨다.

`BLD-` 안에는 다른 문서의 번호(`INF-`)를 인용하는 자리가 있다. 인프라 쪽 기준은 `lc-infra` 가 소유한다.

## 이 폴더에 문서를 더할 때

1. 판정 기준과 근거를 한 파일에 섞지 않는다. `{주제}-guideline.md` 와 `{주제}-rationale.md` 로 나눈다.
2. 기준마다 번호를 붙인다. 접두사는 주제마다 새로 정하고 기존 것과 겹치지 않게 한다.
3. [코드 리뷰 기준](../CODEREVIEW.md)의 표에 적용할 파일 경로와 코드에서 확인할 단서를 더한다. 더하지 않으면 리뷰가 그 문서를 찾지 못한다.
4. 위 표에 줄을 더한다.

이 폴더의 문서는 이 저장소만의 것이 아니라 **공통으로 적용되는 기준**이다. 이 저장소의 사정만 담는 내용은 `*-project-*` 처럼 적용편을 따로 두거나 그 도메인의 설계서에 적는다.
