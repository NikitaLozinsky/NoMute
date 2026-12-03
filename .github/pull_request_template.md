## Что сделано
- 

## Связанная карточка
- `NM-XX` (если применимо)

## Проверки
- [ ] `python3 -m unittest discover -s scripts/tests -p 'test_check_public*.py'` и `python3 scripts/check-public-android.py`
- [ ] `node --test deploy/tests/release.test.mjs`
- [ ] Затронутые модули собраны и протестированы (`backend-java`, `hub`, `web`, `android`)
- [ ] В диффе нет реальных IP, доменов, токенов, `.env` или локальных путей
