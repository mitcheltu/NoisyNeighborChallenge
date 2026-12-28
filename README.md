# Noisy Neighbor Challenge

How many customers can share one telemetry database before they slow each other down, and which techniques fix it?

This project replays real drone flights through a Java gateway into ClickHouse and measures the answer. **Results are not published yet**: the benchmark is still being run and checked.

## What it tests

- **Adding customers** one by one to a single database, with and without the techniques.
- **One heavy customer** slowing down the others, with each technique added in turn:
  1. per-second summaries, so wide charts read far fewer rows
  2. a separate write queue per customer
  3. fair query scheduling, so no customer can take every slot
  4. for comparison, a separate database for the heavy customer
- **Moving a customer** from their own database into the shared one while they keep writing and querying, with row counts and checksums compared on both sides.

The flights are real. The customers are simulated: three recordings are replayed to stand in for all of them.

## Run it

You need Docker, and Node.js for the live page.

```sh
cp .env.example .env          # then set your own passwords
docker compose up -d gateway  # the first start loads 128 million rows and takes a few minutes
npm --prefix web install
npm --prefix web run dev      # open http://localhost:5173
```

Pick a setup, start a run, and watch customers B and C when A gets busy.

Benchmarks write to `results/`:

```sh
docker compose --profile bench run --rm bench quick   # about a minute, to check that everything works
docker compose --profile bench run --rm bench full    # about an hour, on an otherwise idle machine
```

## Tests

Needs Java 17 and Maven. The test databases are optional: without `LAB_TEST_CH`, the tests that need them are skipped.

```sh
docker compose --profile test up -d ch-test ch-test-separate
LAB_TEST_CH=http://localhost:18123 mvn test
```

## Where to look

| File | What it does |
|---|---|
| [`SlotScheduler.java`](src/main/java/lab/SlotScheduler.java) | Fair query scheduling |
| [`IngestBuffer.java`](src/main/java/lab/IngestBuffer.java) | Write queues, batching and back-pressure |
| [`Move.java`](src/main/java/lab/Move.java) | Moving a customer in without downtime |
| [`LoadRunner.java`](src/main/java/lab/LoadRunner.java) | Load on a fixed schedule, so slow replies cannot hide delays |
| [`schema.sql`](db/init/schema.sql) | Tables and per-second summaries |

## Known limits

- One machine and two database cores. The pattern should carry over, the exact numbers will not.
- Queued writes live in memory, so a gateway crash loses them. A durable log such as Kafka would go in front in production.

## Credits

Flights from [PX4 Flight Review](https://review.px4.io), licensed CC-BY. See [CREDITS.md](data/flights/CREDITS.md).
