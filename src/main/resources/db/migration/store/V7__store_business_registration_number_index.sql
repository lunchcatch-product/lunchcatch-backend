/*
 * 점주 아이디 찾기가 사업자등록번호로 가게를 찾는 인덱스 (#223)
 * 같은 번호로 여러 가게를 등록할 수 있어 UNIQUE 로 두지 않는다.
 */
ALTER TABLE store
    ADD INDEX idx_store_business_registration_number (business_registration_number),
    ALGORITHM = INPLACE, LOCK = NONE;
