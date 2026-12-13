/*
 * 템플릿 표와 poster.template_id 를 지운다 (#66).
 * 템플릿을 만들고 고르는 코드는 #47 이 지웠고 포스터는 서버 레이아웃과 생성 이미지로만 만든다.
 * poster.template_id 가 NULL 이 아닌 포스터는 템플릿으로 만든 옛 포스터다. 열을 지우면 생성 포스터와 가를 수 없어 행째 지운다.
 * 그 캠페인은 포스터를 잃으므로 점주가 다시 생성해야 한다(#66 에서 정함).
 * 열을 매핑하지 않는 실행 파일로 올려야 하고, 옛 실행 파일은 열이 없으면 기동하지 못하므로 중단 배포로 적용한다.
 * 순서는 FK 가 정한다. 검수 결과, 포스터, 포스터의 FK 와 열, 템플릿 버전, 템플릿 한도, 템플릿 순이다.
 */
DELETE FROM poster_moderation_result
WHERE poster_id IN (SELECT poster_id FROM poster WHERE template_id IS NOT NULL);

DELETE FROM poster WHERE template_id IS NOT NULL;

ALTER TABLE poster DROP FOREIGN KEY fk_poster_template;

ALTER TABLE poster DROP COLUMN template_id;

DROP TABLE template_version;

DROP TABLE template_quota;

DROP TABLE template;
