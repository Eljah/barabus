# Инвентаризация геопроектов Eljah — 22.12.2026

Проверены доступные списки репозиториев (включая приватные релевантные проекты через GitHub), дерево главных проектов и исходные классы. Для старых периферийных проектов использованы метаданные, README и предшествующая подробная инвентаризация [YOMGAQ](https://github.com/Eljah/yomgaq/blob/81087865fc1af61608f9988526bbccd2a1e9128f/docs/prior-projects.md). Не утверждается, что все старые приложения собраны и запущены или что исследованы все бинарные архивы.

| Проект | Роль в BARABUS |
|---|---|
| [yomgaq](https://github.com/Eljah/yomgaq/tree/81087865fc1af61608f9988526bbccd2a1e9128f) | Основная модель графа, box 2025, Walk/Approaches/Divided/Industrial, OSM loader, Buildings/Place; для КИЧҮ — CrossingGaps/ApartmentDemand/CrossingDemand и классификация дорог. |
| [tizkererlekurman](https://github.com/Eljah/tizkererlekurman/tree/2f6e3c4efbbfb5ff8df74aa18fea30abc6e1df2b) / UrmanRun | Квартирный вес, строгая уникальная привязка кадастрового контура, распределение веса между входами и суммарный вес ветви. |
| osm-sidewalk-checker (private) | Актуальная пятёрка профилей W13, пятый — направленный автомобильный Car; четырём пешеходным соответствует код Walk из YOMGAQ. Не переносится прежняя привязка по 100 м без препятствий. |
| kazan-parking-etl-http (private), kazan-parking-etl | Последний codificator-geo.json; SHA git blob 55660c485c17e383ddec509666791e5b4be12b20 совпадает с копией в YOMGAQ. Не используется парковочная оценка площади двора. |
| [buscrawl](https://github.com/Eljah/buscrawl) | Источник механизма публичного Navi RPC, мониторинг положения транспорта; архивные остановки заменены действующими маршрутами по свежему срезу. |
| [busroutes-gae](https://github.com/Eljah/busroutes-gae), [visualbusroutes](https://github.com/Eljah/visualbusroutes) | Исторические трансп. приложения; не являются свежим реестром. |
| school-mapper, zebraanomaly (private), ucat | Предшествующие адресные/пешеходные/городские геометрические модели; более актуальная реализация в YOMGAQ. |
| gae-wms | Историческая WMS-инфраструктура; не нужен backend. |
| mapregiondensity2, mapregiondensity (private) | Административная агрегированная статистика, не граф. |
| easyhypse, windmodel | Рельеф и ориентирование, модель ветра; не нужны для сетевых расстояний. |
| agaclar, parklight, wonderfullkazan, volgalevel, geodinamika, facebook2pastvu | Тематические геоданные/исторические карты/экскурсионные и природные проекты; не источники свежих домов, тротуаров или маршрутного реестра. |
| bikingFX, biking2, Android-Geocaching, OSMBonusPack, spring-boot-spatial-example | Форки/библиотеки/примеры; не первичный источник данных Казани. |
| tatpollution, busradio, marine-api, GSM-GPRS-GPS-Shield | Смежные транспортные/геоинформационные решения, не замена современному графу или расписанию. |

Снимок OSM обновлён из того же upstream, что YOMGAQ (21.12.2026). Извлечён прежний прямоугольник архива и сохранены полные ссылки OSM. Дома, тротуары и улицы извлечены из него; квартирный каталог закреплён отдельным хешем. 
