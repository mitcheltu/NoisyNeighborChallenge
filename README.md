# Noisy Neighbor Challenge

How many customers can share one telemetry database before they slow each other down, and which techniques fix it?

This project replays real drone flights through a Java gateway into ClickHouse and measures the answer.

**[See the results](https://mitcheltu.github.io/NoisyNeighborChallenge/)**

| Median of 10 machines | Basic shared database | With the techniques |
|---|---|---|
| p99 with 3 customers | 111 ms | 17 ms |
| p99 with 24 customers | 10 s (the timeout) | 55 ms |
| Queries failed with 24 customers | 41% | 0% |
| p99 for the others while one customer runs a big test | 10 s (the timeout) | 30 ms |

A customer with their own database was moved into the shared one 20 times while still working. No rows were lost or changed.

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
docker compose --profile bench run --rm bench full    # over an hour, on an otherwise idle machine
```

### On GitHub

The published numbers come from [GitHub Actions](.github/workflows/benchmark.yml), not from one person's laptop. Pushing a tag starts a run, with a fresh machine for every repeat. The results are saved to the `benchmark-data` branch.

```sh
git tag bench-quick-3 && git push origin bench-quick-3   # a trial on one machine, about 15 minutes
git tag bench-full-2 && git push origin bench-full-2     # the full benchmark on ten machines, about 25 minutes
```

To rebuild the page, copy the CSV files and `source.txt` from that branch into `results/`, then run `python site/build.py`. The build stops if the new numbers contradict what the page says.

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

- Small machines with two virtual processors for the database. The pattern should carry over, the exact numbers will not.
- Queued writes live in memory, so a gateway crash loses them. A durable log such as Kafka would go in front in production.

## Credits

Flights from [PX4 Flight Review](https://review.px4.io), licensed CC-BY. See [CREDITS.md](data/flights/CREDITS.md).
