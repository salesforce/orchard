/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */

package com.salesforce.mce.orchard.system.actor

import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration._
import scala.util.Try

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.{
  ManualTime,
  ScalaTestWithActorTestKit,
  TestProbe
}
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.{ActorContext, Behaviors, TimerScheduler}
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Span}
import org.scalatest.wordspec.AnyWordSpecLike
import play.api.libs.json.{JsValue, Json}
import slick.dbio.DBIO

import com.salesforce.mce.orchard.db.{OrchardDatabase, ResourceInstanceTable, ResourceQuery}
import com.salesforce.mce.orchard.io.{ResourceIO, StubResource}
import com.salesforce.mce.orchard.model.Status

/**
 * Actor-level tests for the resource-manager side of the lifecycle protocol. A ResourceMgr must
 * always complete to its WorkflowMgr with exactly one ResourceTerminated, including when a Shutdown
 * arrives while it is `waiting` between instance attempts -- a state in which no instance is
 * provisioned to drive teardown, so routing into `terminating` would hang forever.
 *
 * The supervision tests spawn a real ResourceInstance through `spawnResourceInstance` against a
 * stubbed provider and database, on manual time so the restart backoff and the terminate-after
 * timer can be driven deterministically.
 */
class ResourceMgrSpec
    extends ScalaTestWithActorTestKit(ManualTime.config) with AnyWordSpecLike with Matchers {

  private val manualTime = ManualTime()

  // The only DB call the tested path makes is a `setTerminated` write whose Int result is discarded.
  private class StubDatabase extends OrchardDatabase(ConfigFactory.empty()) {
    override def sync[T](dbio: DBIO[T]): T = 1.asInstanceOf[T]
  }

  // Shared by a manager and its instance: every write is an `update` whose Int result is discarded,
  // and every read is the instance looking up its own row. Failing writes model the database
  // becoming unavailable mid-lifecycle (the failure that escapes an instance's handler); failing
  // reads model it staying unavailable while the instance restarts.
  private class InstanceStubDatabase(instanceRow: ResourceInstanceTable.R)
      extends OrchardDatabase(ConfigFactory.empty()) {
    @volatile var failReads = false
    @volatile var failAllWrites = false
    val failNextWrites = new AtomicInteger(0)
    val writes = new AtomicInteger(0)
    val reads = new AtomicInteger(0)
    override def sync[T](dbio: DBIO[T]): T = {
      val result: Any =
        if (dbio.getDumpInfo.name == "update") {
          writes.incrementAndGet()
          if (failAllWrites || failNextWrites.getAndDecrement() > 0)
            throw new RuntimeException("database unavailable")
          1
        } else {
          reads.incrementAndGet()
          if (failReads) throw new RuntimeException("database unavailable")
          Option(instanceRow)
        }
      result.asInstanceOf[T]
    }
  }

  // A provider whose cluster is always up; calls are counted.
  private class CountingResourceIO extends ResourceIO {
    val createCalls = new AtomicInteger(0)
    val terminateCalls = new AtomicInteger(0)
    override def create(): Either[Throwable, JsValue] = {
      createCalls.incrementAndGet()
      Right(Spec)
    }
    override def getStatus(instSpec: JsValue): Either[Throwable, Status.Value] =
      Right(Status.Running)
    override def terminate(instSpec: JsValue): Either[Throwable, Status.Value] = {
      terminateCalls.incrementAndGet()
      Right(Status.Finished)
    }
  }

  private val WorkflowId = "wf-test"
  private val ResourceId = "rsc-test"
  private val InstId = 1
  private val Spec = Json.obj("cluster" -> "c-1")
  private val TerminateAfter = 8.hours
  private val RestartBackoff = 5.seconds
  private val MaxRestarts = 2

  private def params(
    ctx: ActorContext[ResourceMgr.Msg],
    database: OrchardDatabase,
    workflowMgr: ActorRef[WorkflowMgr.Msg],
    resourceName: String,
    rscType: String,
    timers: TimerScheduler[ResourceMgr.Msg]
  ) = ResourceMgr.Params(
    ctx,
    database,
    new ResourceQuery(WorkflowId, ResourceId),
    workflowMgr,
    WorkflowId,
    ResourceId,
    resourceName,
    3,
    rscType,
    Json.obj(),
    TerminateAfter,
    timers,
    MaxRestarts
  )

  // Start a ResourceMgr directly in `waiting`, bypassing `apply` (which would read the DB and spawn
  // real ResourceInstances). `waiting`'s Shutdown handler touches only the database, resourceQuery,
  // and workflowMgr, so a hand-built Params is enough to exercise it.
  private def spawnWaitingMgr(workflowMgr: ActorRef[WorkflowMgr.Msg]) = {
    val behavior: Behavior[ResourceMgr.Msg] = Behaviors.setup { ctx =>
      Behaviors.withTimers { timers =>
        val ps = params(ctx, new StubDatabase, workflowMgr, "rsc-name", "rscType", timers)
        ResourceMgr.waiting(ps, 1.second)
      }
    }
    spawn(behavior)
  }

  // An instance row created `age` ago, so its remaining lease is TerminateAfter - age.
  private def instanceRow(status: Status.Value, age: FiniteDuration): ResourceInstanceTable.R =
    ResourceInstanceTable.R(
      WorkflowId,
      ResourceId,
      InstId,
      if (status == Status.Pending) None else Option(Spec),
      status,
      "",
      LocalDateTime.now().minusSeconds(age.toSeconds),
      None,
      None
    )

  // Start a ResourceMgr in `running` with an instance spawned the same way `apply` and `idle` do;
  // the instance ref is sent to `instProbe`.
  private def spawnRunningMgr(
    workflowMgr: ActorRef[WorkflowMgr.Msg],
    database: OrchardDatabase,
    io: ResourceIO,
    resourceName: String,
    instProbe: TestProbe[ActorRef[ResourceInstance.Msg]]
  ) = {
    StubResource.register(resourceName, io)
    val behavior: Behavior[ResourceMgr.Msg] = Behaviors.setup { ctx =>
      Behaviors.withTimers { timers =>
        val ps = params(ctx, database, workflowMgr, resourceName, "StubResource", timers)
        ResourceMgr.spawnResourceInstance(ctx, database, ps, InstId) match {
          case Right(inst) =>
            instProbe ! inst
            ResourceMgr.running(ps, 1.second, inst, InstId)
          case Left(sts) => throw new IllegalStateException(s"instance spawn failed: $sts")
        }
      }
    }
    spawn(behavior)
  }

  // Advance manual time one step at a time until `cond` holds.
  private def advanceUntil(cond: => Boolean, step: FiniteDuration = RestartBackoff): Unit = {
    var steps = 0
    while (!cond && steps < 30) {
      manualTime.timePasses(step)
      // give the restarted actor a moment to run; returns as soon as `cond` holds
      Try(eventually(timeout(Span(200, Millis)))(assert(cond)))
      steps += 1
    }
    assert(cond, "condition not reached while advancing manual time")
  }

  "ResourceMgr in waiting" should {

    "complete with one ResourceTerminated on Shutdown instead of hanging" in {
      val wfMgr = createTestProbe[WorkflowMgr.Msg]()
      val mgr = spawnWaitingMgr(wfMgr.ref)

      mgr ! ResourceMgr.Shutdown(Status.Canceled)

      wfMgr.expectMessage(WorkflowMgr.ResourceTerminated(ResourceId, Status.Canceled))
      // the manager stops after completing, so no further messages follow
      wfMgr.expectNoMessage()
    }

  }

  "ResourceMgr supervising its ResourceInstance" should {

    "restart an instance whose handler throws and still terminate it at its lease" in {
      val wfMgr = createTestProbe[WorkflowMgr.Msg]()
      val replyTo = createTestProbe[ResourceMgr.ResourceInstSpecRsp]()
      val instProbe = createTestProbe[ActorRef[ResourceInstance.Msg]]()
      val io = new CountingResourceIO
      // created 7h50m ago with an 8h lease: about 10 minutes of lease remain
      val db = new InstanceStubDatabase(instanceRow(Status.Activating, TerminateAfter - 10.minutes))
      val mgr = spawnRunningMgr(wfMgr.ref, db, io, "rsc-restart", instProbe)
      eventually(db.reads.get() shouldBe 1)

      // the poll sees the cluster running, but recording that fails, so the handler throws
      db.failNextWrites.set(1)
      mgr ! ResourceMgr.GetResourceInstSpec(replyTo.ref)
      advanceUntil(db.reads.get() == 2) // restarted, re-reading its row
      io.terminateCalls.get() shouldBe 0

      // the lease was re-armed from the persisted creation time: not lost, and not reset to 8h
      manualTime.timePasses(8.minutes)
      io.terminateCalls.get() shouldBe 0
      manualTime.timePasses(3.minutes)
      eventually(io.terminateCalls.get() shouldBe 1)
      io.terminateCalls.get() shouldBe 1
    }

    "not restart an instance that completes a normal shutdown" in {
      val wfMgr = createTestProbe[WorkflowMgr.Msg]()
      val instProbe = createTestProbe[ActorRef[ResourceInstance.Msg]]()
      val io = new CountingResourceIO
      val db = new InstanceStubDatabase(instanceRow(Status.Running, 1.hour))
      val mgr = spawnRunningMgr(wfMgr.ref, db, io, "rsc-normal", instProbe)

      mgr ! ResourceMgr.Shutdown(Status.Finished)

      wfMgr.expectMessage(WorkflowMgr.ResourceTerminated(ResourceId, Status.Finished))
      wfMgr.expectNoMessage()
      io.terminateCalls.get() shouldBe 1
      db.reads.get() shouldBe 1
    }

    "stop the instance without marking the resource Failed when restarts are exhausted" in {
      val wfMgr = createTestProbe[WorkflowMgr.Msg]()
      val replyTo = createTestProbe[ResourceMgr.ResourceInstSpecRsp]()
      val instProbe = createTestProbe[ActorRef[ResourceInstance.Msg]]()
      val io = new CountingResourceIO
      val db = new InstanceStubDatabase(instanceRow(Status.Activating, 1.hour))
      val mgr = spawnRunningMgr(wfMgr.ref, db, io, "rsc-exhausted", instProbe)
      val inst = instProbe.receiveMessage()
      eventually(db.reads.get() shouldBe 1)

      // the handler throws, then every restart fails reading the row
      db.failNextWrites.set(1)
      db.failReads = true
      mgr ! ResourceMgr.GetResourceInstSpec(replyTo.ref)
      advanceUntil(db.reads.get() == 1 + MaxRestarts)
      manualTime.timePasses(RestartBackoff)
      instProbe.expectTerminated(inst)

      // the manager does nothing further: no row written, nothing reported to the workflow
      val writes = db.writes.get()
      manualTime.timePasses(10.minutes)
      wfMgr.expectNoMessage()
      db.writes.get() shouldBe writes
      db.reads.get() shouldBe 1 + MaxRestarts
    }

    "stop the instance when its lease has expired and recording the teardown keeps failing" in {
      val wfMgr = createTestProbe[WorkflowMgr.Msg]()
      val instProbe = createTestProbe[ActorRef[ResourceInstance.Msg]]()
      val io = new CountingResourceIO
      // created past its lease, so each start arms the 5 minute floor, which fires before the
      // restart budget can reset
      val db = new InstanceStubDatabase(instanceRow(Status.Running, TerminateAfter + 1.hour))
      db.failAllWrites = true
      spawnRunningMgr(wfMgr.ref, db, io, "rsc-expired", instProbe)
      val inst = instProbe.receiveMessage()

      advanceUntil(db.reads.get() == 1 + MaxRestarts, 1.minute)
      advanceUntil(io.terminateCalls.get() == 1 + MaxRestarts, 1.minute)
      instProbe.expectTerminated(inst)
      wfMgr.expectNoMessage()
    }

    "tear down a created resource whose activation cannot be recorded before restarting" in {
      val wfMgr = createTestProbe[WorkflowMgr.Msg]()
      val replyTo = createTestProbe[ResourceMgr.ResourceInstSpecRsp]()
      val instProbe = createTestProbe[ActorRef[ResourceInstance.Msg]]()
      val io = new CountingResourceIO
      val db = new InstanceStubDatabase(instanceRow(Status.Pending, 1.minute))
      val mgr = spawnRunningMgr(wfMgr.ref, db, io, "rsc-pending", instProbe)
      eventually(db.reads.get() shouldBe 1)

      // create succeeds but recording the instance spec fails: the restart re-reads Pending, so
      // the resource just created must not be left behind
      db.failNextWrites.set(1)
      mgr ! ResourceMgr.GetResourceInstSpec(replyTo.ref)
      advanceUntil(db.reads.get() == 2)
      io.createCalls.get() shouldBe 1
      io.terminateCalls.get() shouldBe 1

      // the restarted instance provisions afresh on the next request, without a further teardown
      mgr ! ResourceMgr.GetResourceInstSpec(replyTo.ref)
      eventually(io.createCalls.get() shouldBe 2)
      io.terminateCalls.get() shouldBe 1
    }

  }

}
