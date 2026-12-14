/* Copyright (C) 2026 aria2-next contributors. GPL-2.0-or-later. */
#include "http/SegmentPlanner.h"

#include <doctest/doctest.h>

using aria2::http::Range;
using aria2::http::SegmentPlanner;

namespace {
constexpr int64_t MiB = 1 << 20;
}

TEST_CASE("ranges coalesce and report gaps")
{
  aria2::http::RangeSet set;
  set.add(0, 10);
  set.add(20, 30);
  set.add(10, 20);
  CHECK(set.ranges() == std::vector<Range>{{0, 30}});
  set.add(40, 50);
  CHECK(set.total() == 40);
  CHECK(set.covered(25, 45) == 10);
  CHECK(set.firstGap(0, 60) == Range{30, 40});
  CHECK(set.contains(40, 50));
  CHECK_FALSE(set.contains(29, 41));
}

TEST_CASE("nothing is assigned before the length is known")
{
  SegmentPlanner planner(MiB);
  CHECK_FALSE(planner.assign(1));
  planner.place(1, 0, aria2::http::unbounded);
  planner.setLength(10 * MiB);
  CHECK(planner.worker(1)->end == 10 * MiB);
}

TEST_CASE("an idle connection splits an unconsumed range evenly")
{
  SegmentPlanner planner(MiB);
  planner.setLength(16 * MiB);
  planner.place(1, 0, 16 * MiB);
  const auto range = planner.assign(2);
  REQUIRE(range);
  // Two equal unknown speeds share the remainder evenly.
  CHECK(range->first == 8 * MiB);
  CHECK(range->second == 16 * MiB);
  CHECK(planner.worker(1)->end == 8 * MiB);
  CHECK(range->first % 4096 == 0);
}

TEST_CASE("the split point halves the remaining bytes regardless of speed")
{
  SegmentPlanner planner(MiB);
  planner.setLength(64 * MiB);
  planner.place(1, 0, 63 * MiB);
  planner.receive(1, 1);
  planner.updateSpeed(1, 3e6, 1);
  planner.place(2, 63 * MiB, 64 * MiB);
  planner.receive(2, 1);
  planner.updateSpeed(2, 1e6, 1);
  const auto range = planner.assign(3);
  REQUIRE(range);
  const auto kept = planner.worker(1)->end - planner.worker(1)->position;
  const auto given = range->second - range->first;
  CHECK(kept == doctest::Approx(given).epsilon(0.01));
}

TEST_CASE("slow connections split below min-split-size when it pays off")
{
  SegmentPlanner slow(MiB);
  slow.setLength(2 * MiB);
  slow.place(1, 0, 2 * MiB);
  slow.receive(1, MiB / 2);
  slow.updateSpeed(1, 100e3, 1);
  slow.noteStartup(0.5);
  // 1.5 MiB left at 100 kB/s: a new connection (0.5 s to start) wins.
  const auto range = slow.assign(2);
  REQUIRE(range);
  CHECK(range->second == 2 * MiB);

  SegmentPlanner fast(MiB);
  fast.setLength(2 * MiB);
  fast.place(1, 0, 2 * MiB);
  fast.receive(1, MiB / 2);
  fast.updateSpeed(1, 50e6, 1);
  fast.noteStartup(0.5);
  CHECK_FALSE(fast.assign(2)); // done in 30 ms; a new connection cannot win
}

TEST_CASE("small remainders are not split")
{
  SegmentPlanner planner(MiB);
  planner.setLength(MiB + MiB / 2);
  planner.place(1, 0, MiB + MiB / 2);
  CHECK_FALSE(planner.assign(2));
}

TEST_CASE("received bytes beyond the assignment are rejected")
{
  SegmentPlanner planner(MiB);
  planner.setLength(4 * MiB);
  planner.place(1, 0, MiB);
  CHECK(planner.receive(1, 2 * MiB) == MiB);
  CHECK(planner.received().total() == MiB);
}

TEST_CASE("a finished connection takes over a neighbour that has no data")
{
  SegmentPlanner planner(MiB);
  planner.setLength(8 * MiB);
  planner.place(1, 0, 8 * MiB);
  REQUIRE(planner.assign(2));
  planner.receive(1, planner.worker(1)->end);
  std::optional<int> cancelled;
  CHECK(planner.extend(1, cancelled));
  CHECK(cancelled == 2);
  CHECK(planner.worker(1)->end == 8 * MiB);
  CHECK(planner.worker(2) == nullptr);
}

TEST_CASE(
    "a stalled connection is raced only after it had time to show its speed")
{
  SegmentPlanner planner(MiB);
  planner.setLength(4 * MiB);
  planner.place(1, 0, 2 * MiB);
  planner.place(2, 2 * MiB, 4 * MiB);
  planner.receive(1, 2 * MiB);
  planner.updateSpeed(1, 8e6, 1);
  planner.release(1);
  planner.receive(2, 1);
  planner.updateSpeed(2, 1000, 1);
  CHECK_FALSE(planner.assign(3)); // younger than the race threshold
  planner.updateSpeed(2, 1000, 2);
  const auto range = planner.assign(3);
  REQUIRE(range);
  CHECK(range->first == planner.worker(2)->position);
  CHECK(range->second == 4 * MiB);
  // The duplicate is not raced again.
  CHECK_FALSE(planner.assign(4));
  planner.receive(3, range->second - range->first);
  CHECK(planner.redundant() == std::vector<int>{2});
  CHECK(planner.complete());
}

TEST_CASE("copies that never deliver do not block another copy")
{
  SegmentPlanner planner(MiB);
  planner.setLength(2 * MiB);
  planner.place(1, 0, MiB);
  planner.place(2, MiB, 2 * MiB);
  planner.receive(1, MiB);
  planner.updateSpeed(1, 8e6, 1);
  planner.release(1);
  int next = 3;
  // The original and two copies accept their requests but send nothing.
  for (; next < 5; ++next) {
    for (const auto& [id, worker] : planner.workers()) {
      planner.updateSpeed(id, 0, 2);
    }
    REQUIRE(planner.assign(next));
  }
  for (const auto& [id, worker] : planner.workers()) {
    planner.updateSpeed(id, 0, 2);
  }
  const auto range = planner.assign(next);
  REQUIRE(range);
  CHECK(*range == Range{MiB, 2 * MiB});
  // Silent copies are bounded too.
  for (++next; next < 8; ++next) {
    for (const auto& [id, worker] : planner.workers()) {
      planner.updateSpeed(id, 0, 2);
    }
    planner.assign(next);
  }
  for (const auto& [id, worker] : planner.workers()) {
    planner.updateSpeed(id, 0, 2);
  }
  CHECK_FALSE(planner.assign(next));
}

TEST_CASE("a short slow tail is raced when a copy finishes first")
{
  SegmentPlanner planner(MiB);
  planner.setLength(2 * MiB);
  planner.place(1, 0, MiB);
  planner.place(2, MiB, 2 * MiB);
  planner.receive(1, MiB);
  planner.updateSpeed(1, 4e6, 3);
  planner.release(1);
  planner.noteStartup(0.2);
  planner.receive(2, MiB - (60 << 10));
  planner.updateSpeed(2, 40e3, 3);
  // 60 KiB at 40 kB/s: 1.5 s; a copy needs 0.2 s plus 15 ms.
  const auto range = planner.assign(3);
  REQUIRE(range);
  CHECK(range->first == planner.worker(2)->position);
}

TEST_CASE("restored ranges are not assigned again")
{
  SegmentPlanner planner(MiB);
  planner.setLength(4 * MiB);
  planner.restore({{0, 3 * MiB}});
  const auto range = planner.assign(1);
  REQUIRE(range);
  CHECK(*range == Range{3 * MiB, 4 * MiB});
}

TEST_CASE("uniformly slow connections are raced against a faster finished one")
{
  SegmentPlanner planner(MiB);
  planner.setLength(3 * MiB);
  planner.place(1, 0, MiB);
  planner.place(2, MiB, 2 * MiB);
  planner.place(3, 2 * MiB, 3 * MiB);
  planner.receive(1, MiB);
  planner.noteSpeed(400e3);
  planner.release(1);
  for (const int id : {2, 3}) {
    planner.receive(id, 100 << 10);
    for (int tick = 0; tick < 10; ++tick) {
      planner.updateSpeed(id, 32e3, 0.5);
    }
  }
  const auto range = planner.assign(4);
  REQUIRE(range);
  CHECK(range->second % MiB == 0);
}

TEST_CASE("an idle connection takes the tail of the largest remaining part")
{
  SegmentPlanner planner(MiB);
  planner.setLength(20 * MiB);
  planner.place(1, 0, 8 * MiB);
  planner.place(2, 8 * MiB, 20 * MiB);
  planner.receive(1, MiB);
  planner.updateSpeed(1, 100e3, 2);
  planner.receive(2, 2 * MiB);
  planner.updateSpeed(2, 4e6, 2);
  const auto range = planner.assign(3);
  REQUIRE(range);
  CHECK(*range == Range{15 * MiB, 20 * MiB});
  CHECK(planner.worker(1)->end == 8 * MiB);
  CHECK(planner.worker(2)->end == range->first);
}

TEST_CASE("a connection still ramping up is split evenly")
{
  SegmentPlanner planner(MiB);
  planner.setLength(9 * MiB);
  planner.place(1, 0, 8 * MiB);
  planner.place(2, 8 * MiB, 9 * MiB);
  planner.receive(1, 1);
  planner.updateSpeed(1, 50e3, 0.5); // slow start, not yet its speed
  planner.receive(2, 1);
  planner.updateSpeed(2, 4e6, 2);
  const auto range = planner.assign(3);
  REQUIRE(range);
  CHECK(range->second == 8 * MiB);
  CHECK(range->first == 4 * MiB);
}

TEST_CASE("a split never leaves an empty range")
{
  // A young connection measures slow-start speed; the range is judged at the
  // typical speed, which makes 300 KiB too short to split.
  SegmentPlanner planner(MiB);
  planner.setLength(2 * MiB);
  planner.place(1, 0, MiB);
  planner.place(2, MiB, 2 * MiB);
  planner.receive(1, MiB - (300 << 10));
  planner.updateSpeed(1, 50e3, 0.5);
  planner.receive(2, MiB - (64 << 10));
  planner.updateSpeed(2, 4e6, 2);
  planner.noteStartup(0.5);
  for (int id = 3; id < 8; ++id) {
    if (const auto range = planner.assign(id)) {
      CHECK(range->first < range->second);
    }
  }
}

TEST_CASE("a probe and two requests share the file evenly with splitting off")
{
  SegmentPlanner planner(MiB);
  planner.place(1, 0, aria2::http::unbounded);
  planner.setLength(3 * MiB + 1);
  planner.receive(1, 4096);
  planner.planInitial(3, false);
  CHECK(planner.worker(1)->end == MiB + 1);
  CHECK(planner.assign(2) == Range{MiB + 1, 2 * MiB + 1});
  CHECK(planner.assign(3) == Range{2 * MiB + 1, 3 * MiB + 1});
  CHECK(planner.receive(1, MiB) == MiB + 1 - 4096);
  std::optional<int> cancelled;
  CHECK_FALSE(planner.extend(1, cancelled));
  planner.release(1);
  CHECK_FALSE(planner.assign(4, 4 * MiB));
  planner.receive(2, 1024);
  planner.release(2);
  CHECK(planner.assign(5) == Range{MiB + 1025, 2 * MiB + 1});
  planner.receive(5, MiB);
  planner.receive(3, MiB);
  CHECK(planner.complete());
}

TEST_CASE("initial ranges respect minimum size and restored bytes")
{
  SegmentPlanner planner(MiB);
  planner.setLength(5 * MiB);
  planner.restore({{0, MiB / 2}, {MiB, 3 * MiB}});
  planner.planInitial(8, false);
  // Fill the larger missing interval before the partial first part.
  CHECK(planner.assign(1) == Range{3 * MiB, 4 * MiB});
  CHECK(planner.assign(2) == Range{4 * MiB, 5 * MiB});
  CHECK(planner.assign(3) == Range{MiB / 2, MiB});
  CHECK_FALSE(planner.assign(4));
  planner.reset();
  planner.setLength(8 * MiB);
  CHECK(planner.assign(1) == Range{0, 8 * MiB});
  CHECK(planner.assign(2) == Range{4 * MiB, 8 * MiB});
}

TEST_CASE("a fast helper favors a slow tail over a larger fast range")
{
  SegmentPlanner planner(MiB);
  planner.setLength(16 * MiB);
  planner.planInitial(2, true);
  REQUIRE(planner.assign(1));
  REQUIRE(planner.assign(2));
  planner.receive(1, MiB);
  planner.receive(2, 3 * MiB);
  planner.updateSpeed(1, MiB, 2);
  planner.updateSpeed(2, MiB / 4, 2);
  planner.noteStartup(0.25);
  const auto range = planner.assign(3, MiB);
  REQUIRE(range);
  CHECK(planner.worker(1)->end == 8 * MiB);
  CHECK(range->first == planner.worker(2)->end);
  CHECK(range->second == 16 * MiB);
  CHECK(range->first > 12 * MiB); // setup time gives the original a head start
  CHECK(range->first < 13 * MiB);
  planner.receive(1, 8 * MiB);
  planner.receive(2, 8 * MiB);
  planner.receive(3, 8 * MiB);
  CHECK(planner.complete());
  CHECK(planner.received().total() == 16 * MiB);
}

TEST_CASE("every configured lane can start without waiting for a split")
{
  for (int lanes : {3, 5, 8, 16, 32, 64}) {
    SegmentPlanner planner(MiB / 2);
    planner.setLength(64 * MiB);
    planner.place(0, 0, 64 * MiB);
    planner.planInitial(lanes, true);
    auto cursor = planner.worker(0)->end;
    for (int id = 1; id < lanes; ++id) {
      const auto range = planner.assign(id);
      REQUIRE(range);
      CHECK(range->first == cursor);
      const auto part = range->second - cursor;
      CHECK(part >= 64 * MiB / lanes);
      CHECK(part <= 64 * MiB / lanes + 1);
      cursor = range->second;
    }
    CHECK(cursor == 64 * MiB);
  }
}

TEST_CASE("overlap checks resume when data arrives outside normal assignments")
{
  SegmentPlanner planner(MiB);
  planner.setLength(8 * MiB);
  planner.planInitial(2, true);
  REQUIRE(planner.assign(1));
  REQUIRE(planner.assign(2));
  planner.receive(1, MiB);
  CHECK(planner.redundant().empty());
  planner.restore({{4 * MiB, 8 * MiB}});
  CHECK(planner.redundant() == std::vector<int>{2});
  planner.reset();
  planner.setLength(8 * MiB);
  planner.place(1, 0, 8 * MiB);
  planner.place(2, 0, MiB);
  planner.receive(1, MiB);
  CHECK(planner.redundant() == std::vector<int>{2});
}

TEST_CASE("range extension retains covered bytes and joins the next interval")
{
  aria2::http::RangeSet set;
  set.add(0, 100);
  set.add(200, 300);
  set.add(20, 80);
  set.add(100, 150);
  CHECK(set.ranges() == std::vector<Range>{{0, 150}, {200, 300}});
  set.add(100, 200);
  CHECK(set.ranges() == std::vector<Range>{{0, 300}});
}
