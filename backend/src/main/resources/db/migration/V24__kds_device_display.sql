-- K6b (docs/plans/kds-ops.md): each kitchen screen's own look. Kept per device, so a swapped tablet that is
-- re-paired to the same device record keeps it. No row means the defaults (GRID, M, normal contrast, version 0).
create table kds_device_display (
    device_id      uuid    primary key references device (id),
    layout         text    not null check (layout in ('GRID', 'RAIL')),
    density        text    not null check (density in ('S', 'M', 'L')),
    high_contrast  boolean not null,
    version        bigint  not null check (version > 0)
);
