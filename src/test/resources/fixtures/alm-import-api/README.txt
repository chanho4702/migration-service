alm-backend의 내부 import API(/internal/alm/import/**)와 migration-service의 AlmImportClient가 함께 쓰는 계약 픽스처.
두 리포에 같은 파일을 둔다(바이트 동일). 한쪽만 바꾸면 그쪽 계약 테스트는 통과해도 다른 쪽이 깨진 것을 모른다 -
바꿀 때는 두 리포를 함께 고치고 sha256을 대조한다.
*-request.json  = 엔진이 보내는 본문   *-response.json = ALM이 돌려주는 본문(값은 예시, 필드 이름과 타입이 계약)
