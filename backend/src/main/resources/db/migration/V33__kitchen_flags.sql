-- K4 (docs/plans/kds-ops.md §10.4): rush/VIP, kitchen notes, allergens and modifier highlight.

alter table orders add column priority text not null default 'NORMAL' check (priority in ('NORMAL', 'RUSH', 'VIP'));

alter table order_line add column kitchen_note text check (length(kitchen_note) between 1 and 140);

-- The FDA nine plus gluten. Tickets list them by code, so every screen shows them in the same order.
create table allergen (
    code  text primary key,
    label text not null
);
insert into allergen (code, label) values
    ('MILK', 'Milk'), ('EGG', 'Egg'), ('FISH', 'Fish'), ('SHELLFISH', 'Shellfish'), ('TREE_NUT', 'Tree nut'),
    ('PEANUT', 'Peanut'), ('WHEAT', 'Wheat'), ('SOY', 'Soy'), ('SESAME', 'Sesame'), ('GLUTEN', 'Gluten');

create table order_line_allergen (
    order_line_id uuid not null references order_line (id),
    allergen_code text not null references allergen (code),
    primary key (order_line_id, allergen_code)
);

alter table modifier_option add column kds_highlight text not null default 'NONE'
    check (kds_highlight in ('NONE', 'BOLD', 'RED', 'BLUE'));
