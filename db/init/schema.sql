-- origin is 'seed' (fixed history) or 'live' (written during a run). Partitioning on it makes a reset instant.
CREATE TABLE IF NOT EXISTS readings
(
    tenant LowCardinality(String),
    origin LowCardinality(String),
    series LowCardinality(String),
    ts     DateTime64(6, 'UTC') CODEC(DoubleDelta, ZSTD(1)),
    value  Float64 CODEC(ZSTD(1))
)
ENGINE = MergeTree
PARTITION BY origin
ORDER BY (tenant, series, ts);

CREATE TABLE IF NOT EXISTS readings_1s
(
    tenant LowCardinality(String),
    origin LowCardinality(String),
    series LowCardinality(String),
    bucket DateTime('UTC'),
    min_v  SimpleAggregateFunction(min, Float64),
    max_v  SimpleAggregateFunction(max, Float64)
)
ENGINE = AggregatingMergeTree
PARTITION BY origin
ORDER BY (tenant, series, bucket);

-- Filled in every variant, including the baseline, so write cost is the same everywhere.
CREATE MATERIALIZED VIEW IF NOT EXISTS readings_1s_mv TO readings_1s AS
SELECT tenant, origin, series, toDateTime(ts, 'UTC') AS bucket, min(value) AS min_v, max(value) AS max_v
FROM readings
GROUP BY tenant, origin, series, bucket;

-- One loop of each flight, multiplied into history by the seeder.
CREATE TABLE IF NOT EXISTS flight_template
(
    tenant    LowCardinality(String),
    origin    LowCardinality(String),
    series    LowCardinality(String),
    offset_us Int64,
    value     Float64
)
ENGINE = MergeTree
ORDER BY (tenant, series, offset_us);
