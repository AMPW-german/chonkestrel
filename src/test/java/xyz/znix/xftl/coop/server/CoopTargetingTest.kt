package xyz.znix.xftl.coop.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.znix.xftl.Ship
import xyz.znix.xftl.ai.RandomizedTargetCycle
import xyz.znix.xftl.coop.protocol.BeamTarget
import xyz.znix.xftl.coop.protocol.COOP_TARGET_AUTOFIRE_FLAG
import xyz.znix.xftl.coop.protocol.CoopCommandKind
import xyz.znix.xftl.coop.protocol.CoopMessage
import xyz.znix.xftl.coop.protocol.SnapshotCrewAction
import xyz.znix.xftl.coop.protocol.SnapshotPowerLevel
import xyz.znix.xftl.augments.AugmentBlueprint
import xyz.znix.xftl.crew.AbstractCrew
import xyz.znix.xftl.crew.CrewBlueprint
import xyz.znix.xftl.crew.CrewCrystal
import xyz.znix.xftl.crew.CrewSlug
import xyz.znix.xftl.crew.Skill
import xyz.znix.xftl.drones.CombatDrone
import xyz.znix.xftl.drones.DelayedTargetSwitch
import xyz.znix.xftl.drones.HullRepairDrone
import xyz.znix.xftl.game.Difficulty
import xyz.znix.xftl.layout.Room
import xyz.znix.xftl.rendering.Colour
import xyz.znix.xftl.systems.Drones
import xyz.znix.xftl.systems.Hacking
import xyz.znix.xftl.systems.MindControl
import xyz.znix.xftl.systems.SelectedTarget
import xyz.znix.xftl.systems.SystemBlueprint
import xyz.znix.xftl.testkit.InGameTest
import xyz.znix.xftl.weapons.AbstractProjectile
import xyz.znix.xftl.weapons.BeamBlueprint
import xyz.znix.xftl.weapons.DroneBlueprint
import xyz.znix.xftl.testkit.addCrew
import kotlin.random.Random

class CoopTargetingTest {
    @Test
    fun eachEnemyGetsAnIndependentFiveToTwentySecondCycleAndCanShareTargets() {
        val candidates = listOf(1, 2, 3)
        val firstEnemy = RandomizedTargetCycle<Int>(Random(1234))
        val secondEnemy = RandomizedTargetCycle<Int>(Random(1234))

        val firstTarget = firstEnemy.update(0f, candidates)!!
        val secondTarget = secondEnemy.update(0f, candidates)!!
        val firstDelay = firstEnemy.timeToRetargetSeconds()
        val secondDelay = secondEnemy.timeToRetargetSeconds()

        assertEquals(firstTarget, secondTarget)
        assertInRetargetRange(firstDelay)
        assertInRetargetRange(secondDelay)
        assertEquals(firstTarget, firstEnemy.update(4.999f, candidates))

        val nextTarget = firstEnemy.update(firstDelay, candidates)!!
        assertNotEquals(firstTarget, nextTarget)
        assertInRetargetRange(firstEnemy.timeToRetargetSeconds())
        assertEquals(secondDelay, secondEnemy.timeToRetargetSeconds())
    }

    @Test
    fun invalidOrRemovedTargetsAreReplacedImmediately() {
        val cycle = RandomizedTargetCycle<Int>(Random(7))
        assertEquals(1, cycle.update(0f, listOf(1)))
        assertEquals(2, cycle.update(0f, listOf(2)))
        assertNull(cycle.update(0f, emptyList()))
    }

    @Test
    fun droneTargetSwitchWaitsOneSecondAndRestartsWhenDesiredTargetChanges() {
        val switch = DelayedTargetSwitch<Int>(1f)

        assertEquals(1, switch.update(1, 2, 0.75f))
        assertEquals(1, switch.update(1, 2, 0.24f))
        assertEquals(2, switch.update(1, 2, 0.02f))
        assertEquals(2, switch.update(2, 3, 0.5f))
        assertEquals(2, switch.update(2, 4, 0.5f))
        assertTrue(switch.update(2, 4, 0.5f) == 4)
    }

    @Test
    fun enemyArtilleryUsesIndependentRetargetingCyclesAcrossCoopPlayerHulls() {
        val kit = coopBattleKit(enemyShip = "COOP_ARTILLERY_ENEMY")
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        val enemy = kit.state.enemy!!
        assertEquals(2, enemy.artillery.size)
        assertTrue(enemy.artillery[0].coopTargetCycle !== enemy.artillery[1].coopTargetCycle)
        val playerHulls = listOf(kit.player, ally)
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )

        val targetSets = enemy.artillery.map { mutableSetOf<Ship>() }
        val projectileTargets = mutableSetOf<Ship>()
        var elapsed = 0f
        val tick = 1f / HeadlessBattleRuntime.TICKS_PER_SECOND
        while (elapsed < 22f && (targetSets.any { it.size < 2 } || projectileTargets.size < 2)) {
            runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
            elapsed += tick
            enemy.artillery.forEachIndexed { index, artillery ->
                artillery.currentCoopTarget?.let(targetSets[index]::add)
            }
            projectileTargets += (playerHulls + enemy).flatMap { it.projectiles }
                .mapNotNull { (it as? AbstractProjectile)?.targetShip }
                .filter { it in playerHulls }
        }

        for (targets in targetSets) {
            assertEquals(playerHulls.toSet(), targets)
        }
        assertEquals(playerHulls.toSet(), projectileTargets)
    }

    @Test
    fun hostileCombatDronesFollowRotatingTargetsAndRetargetRooms() {
        val kit = coopBattleKit(enemyShip = "COOP_DRONE_ENEMY")
        kit.state.blueprintManager.finishLoading(kit.state.content)
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        val enemy = kit.state.enemy!!
        val playerHulls = listOf(kit.player, ally)
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )

        var drone: CombatDrone? = null
        var elapsed = 0f
        while (drone == null && elapsed < 5f) {
            runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
            elapsed += 1f / HeadlessBattleRuntime.TICKS_PER_SECOND
            drone = enemy.droneSystems.flatMap { it.drones.filterNotNull() }
                .mapNotNull { it.instance as? CombatDrone }
                .firstOrNull()
        }
        assertNotNull(drone)
        val combatDrone = drone!!

        val targets = mutableSetOf<Ship>()
        while (elapsed < 26f && targets.size < 2) {
            runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
            elapsed += 1f / HeadlessBattleRuntime.TICKS_PER_SECOND
            targets += combatDrone.targetShip
            assertTrue(combatDrone.target.ship === combatDrone.targetShip)
        }

        assertEquals(playerHulls.toSet(), targets)
    }

    @Test
    fun enemyTeleporterCanReceiveBoardersFromRemoteCoopHulls() {
        val kit = coopBattleKit(enemyShip = "COOP_TELEPORT_ENEMY")
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        val enemy = kit.state.enemy!!
        val teleporter = enemy.teleporter!!
        enemy.updateAvailablePower()
        teleporter.increasePower()
        kit.addCrew(ally, ally.rooms.first(), AbstractCrew.SlotType.INTRUDER, owner = enemy)

        assertTrue(
            "power=${teleporter.powerSelected}, available=${enemy.powerAvailable}, opponents=${enemy.sys.getOpponentShips(enemy).size}",
            teleporter.isReceiveAvailable,
        )
    }

    @Test
    fun targetedHullRepairDroneLocksOntoFocusedAllyAtLaunch() {
        val kit = coopBattleKit()
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        val droneType = kit.state.blueprintManager["TEST_COOP_SHIP_REPAIR"] as DroneBlueprint
        val drones = kit.player.droneSystems.single()
        drones.drones[0] = Drones.DroneInfo(droneType, null)
        kit.player.dronesCount = 1
        kit.state.enemy?.hardpoints?.forEach { it.weapon = null }
        ally.health--
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )
        runtime.snapshot(1)
        val targetId = runtime.entityId(ally)

        runtime.setHold(SimulationHold.TACTICAL, true)
        val result = runtime.handleCommand(
            1,
            CoopMessage.Command(
                1, 1, 0, 0, CoopCommandKind.SET_DRONE_POWER, 1,
                droneTargetShipId = targetId,
            ),
        )

        assertTrue(result.accepted)
        assertTrue(drones.drones[0]!!.powered)
        assertNull(drones.drones[0]!!.instance)

        runtime.setHold(SimulationHold.TACTICAL, false)
        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))
        val drone = drones.drones[0]!!.instance as? HullRepairDrone
        assertNotNull(drone)
        assertTrue(drone!!.targetShip === ally)
        assertTrue(ally.externalDrones.any { it === drone })
        assertFalse(kit.player.externalDrones.any { it === drone })

        var ticks = 0
        while (ally.health < ally.maxHealth && ticks < 30 * HeadlessBattleRuntime.TICKS_PER_SECOND) {
            runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
            ticks++
        }
        assertEquals(ally.maxHealth, ally.health)
    }

    @Test
    fun untargetedHullRepairDroneDefaultsToOwner() {
        val kit = coopBattleKit()
        val droneType = kit.state.blueprintManager["TEST_COOP_SHIP_REPAIR"] as DroneBlueprint
        val drones = kit.player.droneSystems.single()
        drones.drones[0] = Drones.DroneInfo(droneType, null)
        kit.player.dronesCount = 1
        val runtime = HeadlessBattleRuntime(kit.state)
        runtime.snapshot(1)

        val result = runtime.handleCommand(
            1,
            CoopMessage.Command(1, 1, 0, 0, CoopCommandKind.SET_DRONE_POWER, 1),
        )

        assertTrue(result.accepted)
        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))
        val drone = drones.drones[0]!!.instance as? HullRepairDrone
        assertNotNull(drone)
        assertTrue(drone!!.targetShip === kit.player)
    }

    @Test
    fun targetedHullRepairDroneRejectsHostileTargets() {
        val kit = coopBattleKit()
        val droneType = kit.state.blueprintManager["TEST_COOP_SHIP_REPAIR"] as DroneBlueprint
        val drones = kit.player.droneSystems.single()
        drones.drones[0] = Drones.DroneInfo(droneType, null)
        kit.player.dronesCount = 1
        val runtime = HeadlessBattleRuntime(kit.state)
        runtime.snapshot(1)
        val enemyId = runtime.entityId(kit.state.enemy!!)

        val result = runtime.handleCommand(
            1,
            CoopMessage.Command(
                1, 1, 0, 0, CoopCommandKind.SET_DRONE_POWER, 1,
                droneTargetShipId = enemyId,
            ),
        )

        assertFalse(result.accepted)
        assertNull(drones.drones[0]!!.instance)
        assertFalse(drones.drones[0]!!.powered)
        assertEquals(1, kit.player.dronesCount)
    }

    @Test
    fun commandedSeatWeaponFiresWithAutofireInHeadlessRuntime() {
        val kit = coopBattleKit()
        val runtime = HeadlessBattleRuntime(kit.state)
        val initial = runtime.snapshot(1)
        val enemyRoomId = initial.ships.first { it.hostile }.rooms.first().id
        val weaponIndex = kit.player.hardpoints.indexOfFirst { it.weapon != null }
        assertTrue(weaponIndex >= 0)
        val weapon = kit.player.hardpoints[weaponIndex].weapon!!
        val weapons = kit.player.weaponsFor(weaponIndex)!!
        if (!weapon.isPowered)
            weapons.setWeaponPower(weapon, true)

        val result = runtime.handleCommand(
            1,
            CoopMessage.Command(
                1, 1, weaponIndex.toLong(), 0, CoopCommandKind.TARGET_ENEMY,
                enemyRoomId or COOP_TARGET_AUTOFIRE_FLAG,
            ),
        )

        assertTrue(result.accepted)
        assertTrue(
            kit.player.weaponsFor(weaponIndex)!!.selectedTargets.getTarget(weaponIndex)?.autofire == true,
        )
        assertTrue(
            runtime.snapshot(1).ships.first { !it.hostile }.weapons.first { it.slot == weaponIndex }.autofire,
        )

        weapon.timeCharged = weapon.chargeTime
        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))
        assertTrue(weapon.isFiring)
        assertNotNull(kit.player.weaponsFor(weaponIndex)!!.selectedTargets.getTarget(weaponIndex))
        val firingSnapshot = runtime.snapshot(1).ships.first { !it.hostile }.weapons.first { it.slot == weaponIndex }
        assertTrue(firingSnapshot.firing)
        assertTrue(firingSnapshot.firingProgress >= 0f)

        repeat(20) { runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND) }
        val projectileSnapshot = runtime.snapshot(1).ships.flatMap { it.projectiles }.firstOrNull()
        assertNotNull(projectileSnapshot)
        assertEquals(xyz.znix.xftl.coop.protocol.SnapshotProjectileVisual.LASER, projectileSnapshot!!.visual)
        assertTrue(projectileSnapshot.velocityX != 0f || projectileSnapshot.velocityY != 0f)
    }

    @Test
    fun commandedSeatWeaponTargetCanBeCancelledInHeadlessRuntime() {
        val kit = coopBattleKit()
        val runtime = HeadlessBattleRuntime(kit.state)
        val initial = runtime.snapshot(1)
        val enemyRoomId = initial.ships.first { it.hostile }.rooms.first().id
        val weaponIndex = kit.player.hardpoints.indexOfFirst { it.weapon != null }
        assertTrue(weaponIndex >= 0)
        val weapon = kit.player.hardpoints[weaponIndex].weapon!!
        val weapons = kit.player.weaponsFor(weaponIndex)!!
        if (!weapon.isPowered)
            weapons.setWeaponPower(weapon, true)

        val targetResult = runtime.handleCommand(
            1,
            CoopMessage.Command(
                1, 1, weaponIndex.toLong(), 0, CoopCommandKind.TARGET_ENEMY, enemyRoomId,
            ),
        )
        assertTrue(targetResult.accepted)
        assertNotNull(weapons.selectedTargets.getTarget(weaponIndex))

        val cancelResult = runtime.handleCommand(
            1,
            CoopMessage.Command(
                2, 1, weaponIndex.toLong(), targetResult.revision, CoopCommandKind.CANCEL_ORDER,
                CoopCommandKind.TARGET_ENEMY.ordinal.toLong(),
            ),
        )

        assertTrue(cancelResult.accepted)
        assertNull(weapons.selectedTargets.getTarget(weaponIndex))
        assertNull(runtime.snapshot(1).ships.first { !it.hostile }.weapons.first { it.slot == weaponIndex }.targetRoomId)
    }

    @Test
    fun surrenderedEnemyClearsAutofireTargetsOnEveryPlayerHull() {
        val kit = coopBattleKit(enemyShip = "COOP_SURRENDER_ENEMY")
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        val enemy = kit.state.enemy!!
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )
        val initial = runtime.snapshot(1)
        val enemyRoomId = initial.ships.first { it.hostile }.rooms.first().id
        val hostWeaponIndex = kit.player.hardpoints.indexOfFirst { it.weapon != null }
        val allyWeaponIndex = ally.hardpoints.indexOfFirst { it.weapon != null }
        val hostWeapon = kit.player.hardpoints[hostWeaponIndex].weapon!!
        val allyWeapon = ally.hardpoints[allyWeaponIndex].weapon!!
        hostWeapon.forceSetPowered(true)
        allyWeapon.forceSetPowered(true)

        listOf(1 to hostWeaponIndex, 2 to allyWeaponIndex).forEachIndexed { index, (seatId, weaponIndex) ->
            val result = runtime.handleCommand(
                seatId,
                CoopMessage.Command(
                    index + 1L, 1, weaponIndex.toLong(), 0, CoopCommandKind.TARGET_ENEMY,
                    enemyRoomId or COOP_TARGET_AUTOFIRE_FLAG,
                ),
            )
            assertTrue(result.accepted)
        }
        hostWeapon.timeCharged = hostWeapon.chargeTime
        allyWeapon.timeCharged = allyWeapon.chargeTime

        kit.state.surrenderOffered(enemy)
        val offer = runtime.headlessEventState()?.second ?: error("No surrender offer")
        assertTrue(runtime.chooseHeadlessEventOption(offer.choices.single().choiceId))
        val acceptance = runtime.headlessEventState()?.second ?: error("No surrender acceptance")
        assertTrue(runtime.chooseHeadlessEventOption(acceptance.choices.single().choiceId))
        assertFalse(kit.state.opponents.single { it.ship === enemy }.hostile)

        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))

        assertFalse(hostWeapon.isFiring)
        assertFalse(allyWeapon.isFiring)
        assertNull(kit.player.weaponSystems.single().selectedTargets.getTarget(hostWeaponIndex))
        assertNull(ally.weaponSystems.single().selectedTargets.getTarget(allyWeaponIndex))
    }

    @Test
    fun commandedSeatBeamWeaponFiresInHeadlessRuntime() {
        val kit = coopBattleKit()
        kit.givePlayerBP("TEST_BEAM")
        kit.powerUpAll()
        val weaponIndex = kit.player.hardpoints.indexOfFirst { it.weapon?.type?.name == "TEST_BEAM" }
        assertTrue(weaponIndex >= 0)
        val weapon = kit.player.hardpoints[weaponIndex].weapon as BeamBlueprint.BeamInstance
        val weapons = kit.player.weaponsFor(weaponIndex)!!
        if (!weapon.isPowered)
            weapons.setWeaponPower(weapon, true)
        val runtime = HeadlessBattleRuntime(kit.state)
        val initial = runtime.snapshot(1)
        val enemyShip = kit.state.enemy!!
        val enemySnapshot = initial.ships.first { it.hostile }
        val start = enemyShip.rooms.first().pixelCentre
        val length = (weapon.type as BeamBlueprint).length

        val result = runtime.handleCommand(
            1,
            CoopMessage.Command(
                1, 1, weaponIndex.toLong(), 0, CoopCommandKind.TARGET_BEAM,
                enemySnapshot.id or COOP_TARGET_AUTOFIRE_FLAG,
                beamTarget = BeamTarget(start.x, start.y, 0f, length),
            ),
        )

        assertTrue(result.accepted)
        val target = weapons.selectedTargets.getTarget(weaponIndex) as? SelectedTarget.BeamAim
        assertNotNull(target)
        assertTrue(target!!.autofire)
        assertTrue(target.targetShip === enemyShip)
        assertEquals(start.x, target.startShipPoint.x)
        assertEquals(start.y, target.startShipPoint.y)
        assertEquals(0f, target.angle, 0.0001f)
        assertEquals(length, target.length)

        weapon.timeCharged = weapon.chargeTime
        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))

        assertTrue(weapon.isFiring)
        val beamSnapshot = runtime.snapshot(1).ships.first { it.hostile }.beams.firstOrNull()
        assertNotNull(beamSnapshot)
        assertEquals(start.x, beamSnapshot!!.startX)
        assertEquals(start.y, beamSnapshot.startY)
        assertEquals(0f, beamSnapshot.angle, 0.0001f)
        assertEquals(length, beamSnapshot.length)
    }

    @Test
    fun runtimeSnapshotPublishesBattleVisualState() {
        val kit = coopBattleKit()
        val room = kit.player.rooms.first()
        room.spawnFireAt(0)
        room.spawnBreachAt((room.cellCount - 1).coerceAtLeast(0))
        kit.player.playCentredAnimation(kit.state.animations["dummy_anim"], room.pixelCentre)
        kit.player.showDamageTextAt(room.pixelCentre, 3, Colour.white)
        val droneType = kit.state.blueprintManager["TEST_COOP_SHIP_REPAIR"] as DroneBlueprint
        droneType.makeInstance().init(kit.player)
        val interiorDroneType = kit.state.blueprintManager["TEST_COOP_REPAIR"] as DroneBlueprint
        interiorDroneType.makeInstance().init(kit.player)
        val weaponsSystem = kit.player.weaponSystems.single()
        weaponsSystem.dealDamage(1, 2)
        weaponsSystem.repair(0.25f)
        weaponsSystem.attack(0.5f)
        val piloting = kit.player.piloting!!
        piloting.dealDamage(1, 0)
        piloting.repair(0.5f)
        val runtime = HeadlessBattleRuntime(kit.state)

        val ship = runtime.snapshot(1).ships.first { !it.hostile }
        val roomSnapshot = ship.rooms.first { it.localRoomId == room.id }

        assertEquals(listOf(0), roomSnapshot.fires.map { it.slot })
        assertEquals(listOf(room.cellCount - 1), roomSnapshot.breaches.map { it.slot })
        val weaponsDamage = ship.rooms.first { it.localRoomId == weaponsSystem.room!!.id }.systemDamage
        assertNotNull(weaponsDamage)
        assertEquals(weaponsSystem.energyLevels, weaponsDamage!!.energyLevels)
        assertEquals(1, weaponsDamage.damagedEnergyLevels)
        assertEquals(0.25f, weaponsDamage.repairProgress, 0.0001f)
        assertEquals(0.5f, weaponsDamage.damageProgress, 0.0001f)
        assertEquals(10f, weaponsDamage.ionTimer, 0.0001f)
        assertEquals(-1, weaponsDamage.ionPowerLimit)
        val pilotDamage = ship.rooms.first { it.localRoomId == piloting.room!!.id }.systemDamage
        assertNotNull(pilotDamage)
        assertEquals(piloting.energyLevels, pilotDamage!!.energyLevels)
        assertEquals(1, pilotDamage.damagedEnergyLevels)
        assertEquals(0.5f, pilotDamage.repairProgress, 0.0001f)
        val weaponIndex = kit.player.hardpoints.indexOfFirst { it.weapon != null }
        assertEquals("TEST_COOP_LASER", ship.weapons.first { it.slot == weaponIndex }.blueprintId)
        assertTrue(ship.floatingAnimations.any { it.animationId == "dummy_anim" })
        assertTrue(ship.damageTexts.any { it.imageName == "Text_3_L" })
        assertTrue(ship.drones.any { it.blueprintId == "TEST_COOP_SHIP_REPAIR" })
        assertTrue(ship.interiorDrones.any { it.blueprintId == "TEST_COOP_REPAIR" && it.movementSpeed > 0f })
    }

    @Test
    fun runtimeSnapshotPublishesAuthoritativeCrewAnimationState() {
        val kit = coopBattleKit()
        val room = kit.player.rooms.first()
        val crew = kit.addCrew(kit.player, room)
        room.spawnFireAt(0)
        val initialRevision = crew.coopAnimationRevision
        val runtime = HeadlessBattleRuntime(kit.state)

        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)

        val snapshotCrew = runtime.snapshot(1).ships.first { !it.hostile }.crew
            .single { it.name == crew.info.name }
        assertEquals(SnapshotCrewAction.FIRE_FIGHTING, snapshotCrew.animation.action)
        assertTrue(snapshotCrew.animation.animationId.startsWith("human_fire_"))
        assertTrue(snapshotCrew.animation.loop)
        assertEquals(0, snapshotCrew.animation.fireSlot)
        assertTrue(snapshotCrew.animation.duration > 0f)
        assertTrue(snapshotCrew.animation.revision > initialRevision)
    }

    @Test
    fun commandedCrystalLockdownSealsRoomAndPublishesCooldown() {
        val kit = coopBattleKit()
        val room = kit.player.rooms.first()
        val crystal = kit.addCrew(kit.player, room, race = "crystal") as CrewCrystal
        val runtime = HeadlessBattleRuntime(kit.state)
        runtime.snapshot(1)
        val command = CoopMessage.Command(
            1, 1, runtime.entityId(crystal), 0, CoopCommandKind.ACTIVATE_LOCKDOWN, 0,
        )

        assertTrue(runtime.handleCommand(1, command).accepted)
        assertTrue(room.isLockedDown)
        assertTrue(room.doors.isNotEmpty())
        assertTrue(room.doors.all { it.isSealed })
        assertEquals(CrewCrystal.LOCKDOWN_COOLDOWN, crystal.lockdownCooldown, 0.001f)
        assertFalse(runtime.handleCommand(1, command.copy(commandId = 2)).accepted)

        repeat(HeadlessBattleRuntime.TICKS_PER_SECOND) {
            runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        }
        val ship = runtime.snapshot(1).ships.single { !it.hostile }
        val roomSnapshot = ship.rooms.single { it.localRoomId == room.id }
        val crewSnapshot = ship.crew.single { it.id == runtime.entityId(crystal) }
        assertEquals(room.lockdownTime, roomSnapshot.lockdownTime, 0.001f)
        assertEquals(room.lockdownDuration, roomSnapshot.lockdownDuration, 0.001f)
        val cooldown = crewSnapshot.lockdownCooldown!!
        assertEquals(crystal.lockdownCooldown, cooldown, 0.001f)
        assertTrue(roomSnapshot.lockdownTime < CrewCrystal.LOCKDOWN_TIME)
        assertTrue(cooldown < CrewCrystal.LOCKDOWN_COOLDOWN)
    }

    @Test
    fun atomicPowerRedistributionSucceedsAfterReactorPowerLoss() {
        val kit = coopBattleKit()
        val ship = kit.player
        val engines = ship.engineSystems.single()
        engines.energyLevels = 2

        val originalSupply = ship.mainSystems.sumOf { it.powerSelected }
        ship.purchasedReactorPower = originalSupply - 1
        ship.updateAvailablePower()
        assertEquals(originalSupply - 1, ship.mainSystems.sumOf { it.powerSelected })
        assertEquals(0, ship.powerAvailable)

        val runtime = HeadlessBattleRuntime(kit.state)
        val snapshot = runtime.snapshot(1)
        val shipSnapshot = snapshot.ships.first { !it.hostile }
        val engineSnapshot = shipSnapshot.systems.first { it.name == "engines" }
        assertEquals(engines.undamagedEnergy, engineSnapshot.usablePower)
        assertEquals(0, shipSnapshot.powerReserve.sumOf { it.amount })
        val donorSnapshot = shipSnapshot.systems.first { it.name != "engines" && it.selectedPower > 0 }
        val donorTarget = donorSnapshot.selectedPower - 1
        val engineTarget = engineSnapshot.selectedPower + 1
        val powerLevels = shipSnapshot.systems.map { system ->
            SnapshotPowerLevel(
                system.id,
                when (system.id) {
                    donorSnapshot.id -> donorTarget
                    engineSnapshot.id -> engineTarget
                    else -> system.selectedPower
                },
            )
        }
        val overBudgetLevels = shipSnapshot.systems.map { system ->
            SnapshotPowerLevel(
                system.id,
                if (system.id == engineSnapshot.id) engineTarget else system.selectedPower,
            )
        }
        val overBudget = runtime.handleCommand(
            1,
            CoopMessage.Command(
                1,
                snapshot.encounterId,
                engineSnapshot.id,
                0,
                CoopCommandKind.SET_SYSTEM_POWER,
                0,
                overBudgetLevels,
            ),
        )
        assertFalse(overBudget.accepted)
        assertEquals(donorSnapshot.selectedPower, ship.mainSystems.first { it.codename == donorSnapshot.name }.powerSelected)
        assertEquals(engineSnapshot.selectedPower, engines.powerSelected)

        val result = runtime.handleCommand(
            1,
            CoopMessage.Command(
                1,
                snapshot.encounterId,
                engineSnapshot.id,
                0,
                CoopCommandKind.SET_SYSTEM_POWER,
                0,
                powerLevels,
            ),
        )

        assertTrue("Power redistribution rejected: ${result.reason}", result.accepted)
        val donorSystem = ship.mainSystems.first { it.codename == donorSnapshot.name }
        assertEquals(donorTarget, donorSystem.powerSelected)
        assertEquals(engineTarget, engines.powerSelected)
        assertEquals(0, ship.powerAvailable)
    }

    @Test
    fun coopAlliedHullDoesNotFireWithoutACommandedTarget() {
        val kit = coopBattleKit()
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )
        val weaponIndex = ally.hardpoints.indexOfFirst { it.weapon != null }
        assertTrue(weaponIndex >= 0)
        val weapon = ally.hardpoints[weaponIndex].weapon!!
        val weapons = ally.weaponsFor(weaponIndex)!!
        if (!weapon.isPowered)
            weapons.setWeaponPower(weapon, true)
        weapon.timeCharged = weapon.chargeTime

        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))

        assertFalse(weapon.isFiring)
        assertNull(weapons.selectedTargets.getTarget(weaponIndex))
    }

    @Test
    fun commandedAlliedCrewEarnsWeaponSkillInHeadlessRuntime() {
        val kit = coopBattleKit()
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )
        val weaponsSystem = ally.weaponSystems.single()
        val weaponsRoom = weaponsSystem.room!!
        val weaponIndex = ally.hardpoints.indexOfFirst { it.weapon != null }
        val weapon = ally.hardpoints[weaponIndex].weapon!!
        val weapons = ally.weaponsFor(weaponIndex)!!
        if (!weapon.isPowered)
            weapons.setWeaponPower(weapon, true)
        val crew = kit.addCrew(ally, weaponsRoom)
        var warmupTicks = 0
        while (weaponsSystem.manningCrew !== crew && warmupTicks < 600) {
            runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
            warmupTicks++
        }
        assertTrue(weaponsSystem.manningCrew === crew)

        val initial = runtime.snapshot(1)
        val enemyRoomId = initial.ships.first { it.hostile }.rooms.first().id
        val result = runtime.handleCommand(
            2,
            CoopMessage.Command(3, 1, weaponIndex.toLong(), 0, CoopCommandKind.TARGET_ENEMY, enemyRoomId),
        )
        assertTrue(result.accepted)

        weapon.timeCharged = weapon.chargeTime
        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))

        assertTrue(weapon.isFiring)
        assertTrue(crew.info.skills.getValue(Skill.WEAPONS) > 0f)
    }

    @Test
    fun runtimeSnapshotPublishesAuthoritativeSkillProgression() {
        val kit = coopBattleKit()
        val crew = kit.addCrew(kit.player, kit.player.rooms.first())
        val progress = Skill.entries.mapIndexed { index, _ -> index / (Skill.entries.size - 1f) }
        Skill.entries.zip(progress).forEach { (skill, value) -> crew.info.skills[skill] = value }
        val runtime = HeadlessBattleRuntime(kit.state)

        val snapshotCrew = runtime.snapshot(1).ships.first { !it.hostile }.crew.single()
        assertEquals(progress, snapshotCrew.skillProgress)

        crew.addSkillPoint(Skill.WEAPONS)
        val updated = runtime.snapshot(1).ships.first { !it.hostile }.crew.single()
        assertEquals(
            progress[Skill.WEAPONS.ordinal] + Skill.WEAPONS.amountPerAction,
            updated.skillProgress[Skill.WEAPONS.ordinal],
            0.0001f,
        )
    }

    @Test
    fun multiChargeWeaponStateIsInTheBattleSnapshot() {
        val kit = coopBattleKit(playerShip = "PLAYER_SHIP_COOP_CHARGE_TEST")
        val weapon = kit.player.hardpoints[0].weapon!!
        weapon.extraCharges = 2
        weapon.timeCharged = 2.5f
        val runtime = HeadlessBattleRuntime(kit.state)

        val snapshot = runtime.snapshot(1).ships.first { !it.hostile }.weapons.single()
        assertEquals(2, snapshot.extraCharges)
        assertEquals(0.25f, snapshot.chargeProgress, 0.0001f)
    }

    private fun coopBattleKit(
        playerShip: String = "PLAYER_SHIP_COOP_TEST",
        enemyShip: String = "COOP_TARGET_ENEMY",
    ): InGameTest {
        val kit = InGameTest(
            extraBlueprints = listOf(COOP_BLUEPRINTS),
            extraAnimations = listOf(COOP_ANIMATIONS),
            extraEvents = listOf(COOP_EVENTS),
            playerShip = playerShip,
        )
        kit.powerUpAll()
        kit.state.debugSpawnShip(kit.state.eventManager.getShip(enemyShip), Difficulty.NORMAL, 0, 1)
        val enemy = kit.state.enemy!!
        kit.addCrew(enemy, enemy.rooms.first())
        return kit
    }

    private fun snapshotRoomId(runtime: HeadlessBattleRuntime, ship: Ship, room: Room): Long {
        val snapshot = runtime.snapshot(1)
        return snapshot.ships.single { it.id == runtime.entityId(ship) }.rooms
            .single { it.localRoomId == room.id }.id
    }

    @Test
    fun mindControlOrderShowsWhilePausedAndWaitsForEnemyCloakToDrop() {
        val kit = coopBattleKit(enemyShip = "COOP_CLOAK_ENEMY")
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_MIND_TEST")
        val mind = ally.mindControl!!
        assertTrue(mind.setPowerLevelForCommand(1))
        ally.augments.add(kit.state.blueprintManager["LIFE_SCANNER"] as AugmentBlueprint)
        ally.cargoUpdated()
        val runtime = HeadlessBattleRuntime(kit.state, seatShips = mapOf(1 to kit.player, 2 to ally))
        val enemy = kit.state.enemy!!
        val target = enemy.crew.single()
        val cloak = enemy.cloaking!!
        enemy.purchasedReactorPower = enemy.mainSystems.sumOf { it.energyLevels }
        enemy.updateAvailablePower()
        assertTrue(cloak.setPowerLevelForCommand(1))
        val roomId = snapshotRoomId(runtime, enemy, target.room)
        val systemId = runtime.entityId(mind)
        val command = CoopMessage.Command(1, 1, systemId, 0, CoopCommandKind.TARGET_MIND_CONTROL, roomId)
        fun mindSnapshot() = runtime.snapshot(1).ships.single { it.ownerSeatId == 2 }
            .systems.single { it.id == systemId }

        runtime.setHold(SimulationHold.TACTICAL, true)
        assertFalse(runtime.handleCommand(1, command).accepted)
        val friendlyRoomId = snapshotRoomId(runtime, kit.player, kit.player.rooms.first())
        assertTrue(runtime.handleCommand(2, command.copy(value = friendlyRoomId)).accepted)
        assertTrue(runtime.handleCommand(2, command).accepted)
        assertEquals(roomId, mindSnapshot().mindControlPendingRoomId)
        assertEquals(0, runtime.advance(1.0))
        assertNull(mind.controlledCrew)

        cloak.timeRemaining = 1f
        runtime.setHold(SimulationHold.TACTICAL, false)
        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))
        assertTrue(enemy.isCloakActive)
        assertEquals(roomId, mindSnapshot().mindControlPendingRoomId)
        assertNull(mind.controlledCrew)

        cloak.timeRemaining = 0.001f
        repeat(2) { assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)) }
        assertNull(mindSnapshot().mindControlPendingRoomId)
        assertEquals(target, mind.controlledCrew)
        val controlled = runtime.snapshot(1).ships.single { it.hostile }.crew.single { it.id == runtime.entityId(target) }
        assertEquals(systemId, controlled.mindControlledBySystemId)
    }

    @Test
    fun mindControlCanTargetAnEnemyBoarderOnAnotherFleetShip() {
        val kit = coopBattleKit()
        kit.player.superShield = 1
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_MIND_TEST")
        val mind = ally.mindControl!!
        assertTrue(mind.setPowerLevelForCommand(1))
        val enemy = kit.state.enemy!!
        val room = kit.player.rooms.first()
        val boarder = kit.addCrew(kit.player, room, AbstractCrew.SlotType.INTRUDER, owner = enemy)
        val runtime = HeadlessBattleRuntime(kit.state, seatShips = mapOf(1 to kit.player, 2 to ally))
        val roomId = snapshotRoomId(runtime, kit.player, room)
        val systemId = runtime.entityId(mind)

        val result = runtime.handleCommand(
            2,
            CoopMessage.Command(1, 1, systemId, 0, CoopCommandKind.TARGET_MIND_CONTROL, roomId),
        )
        assertTrue(result.accepted)
        repeat(2) { assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)) }

        assertEquals(boarder, mind.controlledCrew)
        assertEquals(mind, boarder.mindControlledBy)
        val controlled = runtime.snapshot(1).ships.single { it.ownerSeatId == 1 }.crew
            .single { it.id == runtime.entityId(boarder) }
        assertEquals(systemId, controlled.mindControlledBySystemId)
    }

    @Test
    fun mindControlCountersEnemyControlOfCrewOnAnotherFleetShip() {
        val kit = coopBattleKit(enemyShip = "COOP_MIND_ENEMY")
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_MIND_TEST")
        val mind = ally.mindControl!!
        assertTrue(mind.setPowerLevelForCommand(1))
        val enemy = kit.state.enemy!!
        enemy.purchasedReactorPower = enemy.mainSystems.sumOf { it.energyLevels }
        enemy.updateAvailablePower()
        val enemyMind = enemy.mindControl!!
        assertTrue(enemyMind.setPowerLevelForCommand(1))
        val room = kit.player.rooms.first()
        val friendlyCrew = kit.addCrew(kit.player, room)
        enemyMind.debugControl(friendlyCrew)
        assertEquals(enemyMind, friendlyCrew.mindControlledBy)
        val runtime = HeadlessBattleRuntime(kit.state, seatShips = mapOf(1 to kit.player, 2 to ally))
        val roomId = snapshotRoomId(runtime, kit.player, room)
        val systemId = runtime.entityId(mind)

        val result = runtime.handleCommand(
            2,
            CoopMessage.Command(1, 1, systemId, 0, CoopCommandKind.TARGET_MIND_CONTROL, roomId),
        )
        assertTrue(result.accepted)
        repeat(2) { assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)) }

        assertNull(friendlyCrew.mindControlledBy)
        assertNull(mind.controlledCrew)
    }

    @Test
    fun mindControlDoesNotCounterAnotherFleetShipsControl() {
        val kit = coopBattleKit(playerShip = "PLAYER_SHIP_COOP_MIND_TEST")
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_MIND_TEST")
        val hostMind = kit.player.mindControl!!
        assertTrue(hostMind.setPowerLevelForCommand(1))
        val mind = ally.mindControl!!
        assertTrue(mind.setPowerLevelForCommand(1))
        val enemy = kit.state.enemy!!
        val room = kit.player.rooms.first()
        val boarder = kit.addCrew(kit.player, room, AbstractCrew.SlotType.INTRUDER, owner = enemy)
        hostMind.debugControl(boarder)
        assertEquals(hostMind, boarder.mindControlledBy)
        val runtime = HeadlessBattleRuntime(kit.state, seatShips = mapOf(1 to kit.player, 2 to ally))
        val roomId = snapshotRoomId(runtime, kit.player, room)
        val systemId = runtime.entityId(mind)

        val result = runtime.handleCommand(
            2,
            CoopMessage.Command(1, 1, systemId, 0, CoopCommandKind.TARGET_MIND_CONTROL, roomId),
        )
        assertTrue(result.accepted)
        repeat(2) { assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)) }

        assertEquals(hostMind, boarder.mindControlledBy)
        assertNull(mind.controlledCrew)
    }

    @Test
    fun cloakingCommandActivatesExpiresAndStopsEnemyWeaponCharging() {
        val kit = coopBattleKit("PLAYER_SHIP_COOP_CLOAK_TEST", "COOP_ARMED_ENEMY")
        val cloak = kit.player.cloaking!!
        assertTrue(cloak.setPowerLevelForCommand(1))
        val enemy = kit.state.enemy!!
        val enemyWeaponIndex = enemy.hardpoints.indexOfFirst { it.weapon != null }
        assertTrue(enemyWeaponIndex >= 0)
        val enemyWeapon = enemy.hardpoints[enemyWeaponIndex].weapon!!
        enemyWeapon.forceSetPowered(true)
        enemy.weaponSystems.single().selectedTargets.targetRoom(enemyWeaponIndex, kit.player.rooms.first())
        enemyWeapon.timeCharged = 0f
        val runtime = HeadlessBattleRuntime(kit.state)
        val systemId = runtime.entityId(cloak)
        runtime.snapshot(1)
        fun cloakSnapshot() = runtime.snapshot(1).ships.single { !it.hostile }.systems.single { it.id == systemId }

        val result = runtime.handleCommand(
            1,
            CoopMessage.Command(1, 1, systemId, 0, CoopCommandKind.ACTIVATE_CLOAKING, 0),
        )

        assertTrue(result.accepted)
        assertTrue(cloak.active)
        assertTrue(kit.player.isCloakActive)
        assertEquals(5f, cloakSnapshot().cloakTimeRemaining!!, 0.0001f)
        assertEquals(0.5f, cloakSnapshot().cloakAnimationTimer!!, 0.0001f)

        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))
        assertEquals(0f, enemyWeapon.timeCharged, 0.0001f)

        cloak.timeRemaining = 0.001f
        repeat(2) { assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)) }
        assertFalse(cloak.active)
        assertNull(cloakSnapshot().cloakTimeRemaining)
        assertTrue(cloakSnapshot().cloakAnimationTimer!! > 0f)

        enemyWeapon.timeCharged = 0f
        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))
        assertTrue(enemyWeapon.timeCharged > 0f)
    }

    @Test
    fun cloakedEnemyStopsUntargetedWeaponsOnEveryPlayerHull() {
        val kit = coopBattleKit(enemyShip = "COOP_CLOAK_ENEMY")
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        val enemy = kit.state.enemy!!
        enemy.purchasedReactorPower = enemy.mainSystems.sumOf { it.energyLevels }
        enemy.updateAvailablePower()
        assertTrue(enemy.cloaking!!.setPowerLevelForCommand(1))
        enemy.cloaking!!.timeRemaining = 5f
        val hostWeapon = kit.player.hardpoints.first { it.weapon != null }.weapon!!
        val allyWeapon = ally.hardpoints.first { it.weapon != null }.weapon!!
        hostWeapon.forceSetPowered(true)
        allyWeapon.forceSetPowered(true)
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )

        repeat(2) { assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)) }
        hostWeapon.timeCharged = 0f
        allyWeapon.timeCharged = 0f
        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))

        assertEquals(0f, hostWeapon.timeCharged, 0.0001f)
        assertEquals(0f, allyWeapon.timeCharged, 0.0001f)
    }

    @Test
    fun enemyWeaponsKeepChargingWhileAnyPlayerHullIsUncloaked() {
        val kit = coopBattleKit("PLAYER_SHIP_COOP_CLOAK_TEST", "COOP_ARMED_ENEMY")
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        kit.player.cloaking!!.timeRemaining = 5f
        val enemy = kit.state.enemy!!
        val enemyWeaponIndex = enemy.hardpoints.indexOfFirst { it.weapon != null }
        val enemyWeapon = enemy.hardpoints[enemyWeaponIndex].weapon!!
        enemyWeapon.forceSetPowered(true)
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )

        repeat(2) { assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)) }
        enemy.weaponSystems.single().selectedTargets.unTarget(enemyWeaponIndex)
        enemyWeapon.timeCharged = 0f
        assertEquals(1, runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND))

        assertFalse(ally.isCloakActive)
        assertTrue(enemyWeapon.timeCharged > 0f)
    }


    @Test
    fun twoSeatsCanHackTheSameEnemySystemIndependently() {
        val kit = coopBattleKit("PLAYER_SHIP_COOP_HACK_TEST")
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_HACK_TEST")
        val playerHacking = kit.player.hacking!!
        val allyHacking = ally.hacking!!
        assertTrue(playerHacking.setPowerLevelForCommand(1))
        assertTrue(allyHacking.setPowerLevelForCommand(1))
        kit.player.dronesCount = 2
        ally.dronesCount = 2
        val enemy = kit.state.enemy!!
        val targetSystem = enemy.weaponSystems.single()
        val targetRoom = targetSystem.room!!
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )
        runtime.snapshot(1)
        val targetRoomId = snapshotRoomId(runtime, enemy, targetRoom)
        val playerSystemId = runtime.entityId(playerHacking)
        val allySystemId = runtime.entityId(allyHacking)
        fun launchCommand(commandId: Long, systemId: Long) =
            CoopMessage.Command(commandId, 1, systemId, 0, CoopCommandKind.TARGET_HACKING, targetRoomId)
        fun pulseCommand(commandId: Long, systemId: Long) =
            CoopMessage.Command(commandId, 1, systemId, 0, CoopCommandKind.ACTIVATE_HACKING, 0)
        fun hackingSnapshot(seatId: Int, systemId: Long) = runtime.snapshot(1).ships
            .single { it.ownerSeatId == seatId }.systems.single { it.id == systemId }
        fun targetSnapshot() = runtime.snapshot(1).ships.single { it.hostile }
            .systems.single { it.id == runtime.entityId(targetSystem) }

        assertFalse(runtime.handleCommand(1, launchCommand(30, allySystemId)).accepted)
        val ownRoomId = snapshotRoomId(runtime, kit.player, playerHacking.room!!)
        assertFalse(
            runtime.handleCommand(
                1,
                CoopMessage.Command(31, 1, playerSystemId, 0, CoopCommandKind.TARGET_HACKING, ownRoomId),
            ).accepted,
        )
        runtime.setHold(SimulationHold.TACTICAL, true)
        assertTrue(runtime.handleCommand(1, launchCommand(32, playerSystemId)).accepted)
        assertTrue(runtime.handleCommand(2, launchCommand(33, allySystemId)).accepted)
        assertEquals(targetRoomId, hackingSnapshot(1, playerSystemId).hackingPendingRoomId)
        assertEquals(targetRoomId, hackingSnapshot(2, allySystemId).hackingPendingRoomId)
        assertFalse(hackingSnapshot(1, playerSystemId).hackingProbeLaunched!!)
        assertEquals(0, runtime.advance(1.0))
        assertFalse(playerHacking.droneLaunched)

        assertFalse(runtime.handleCommand(1, pulseCommand(34, playerSystemId)).accepted)
        runtime.setHold(SimulationHold.TACTICAL, false)
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        assertTrue(hackingSnapshot(1, playerSystemId).hackingProbeLaunched!!)
        assertFalse(hackingSnapshot(1, playerSystemId).hackingProbeLanded!!)

        var elapsed = 0f
        while (!(playerHacking.droneLanded && allyHacking.droneLanded) && elapsed < 10f) {
            runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
            elapsed += 1.0f / HeadlessBattleRuntime.TICKS_PER_SECOND
        }
        assertTrue("The first probe did not land", playerHacking.droneLanded)
        assertTrue("The second probe did not land", allyHacking.droneLanded)
        assertEquals(setOf(playerHacking, allyHacking), targetSystem.hackingAttackers.toSet())
        assertTrue(hackingSnapshot(1, playerSystemId).hackingProbeLanded!!)
        assertTrue(targetSnapshot().hackedPoweredUp)
        assertFalse(targetSnapshot().hackedActive)

        assertTrue(runtime.handleCommand(1, pulseCommand(35, playerSystemId)).accepted)
        repeat(30) { runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND) }
        assertTrue(runtime.handleCommand(2, pulseCommand(36, allySystemId)).accepted)
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        assertTrue(playerHacking.active)
        assertTrue(allyHacking.active)
        assertTrue(targetSystem.isHackActive)
        assertTrue(targetSnapshot().hackedActive)
        assertTrue(hackingSnapshot(1, playerSystemId).hackingPulseTimeRemaining!! > 0f)
        assertTrue(hackingSnapshot(2, allySystemId).hackingPulseTimeRemaining!! > 0f)

        // When the first pulse ends half a second before the second, the target
        // stays hacked rather than multiplying or cancelling the effect.
        repeat(224) { runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND) }
        assertFalse(playerHacking.active)
        assertTrue(allyHacking.active)
        assertTrue(targetSystem.isHackActive)
        val firstCooldown = runtime.snapshot(1).ships.single { it.ownerSeatId == 1 }
            .rooms.single { it.localRoomId == playerHacking.room!!.id }.systemDamage
        assertNotNull(firstCooldown)
        assertTrue(firstCooldown!!.ionTimer > 0f)

        playerHacking.removeProbe()
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        assertEquals(listOf(allyHacking), targetSystem.hackingAttackers)
        assertTrue(targetSystem.isHackedPoweredUp)
        assertTrue(targetSystem.isHackActive)
    }

    @Test
    fun roomTargetedTeleportCommandsMoveCrewAndStartCooldown() {
        val kit = coopBattleKit("PLAYER_SHIP_COOP_TELEPORT_TEST")
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TELEPORT_TEST")
        val allyTeleporter = ally.teleporterSystems.single()
        assertTrue(allyTeleporter.setPowerLevelForCommand(1))
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )
        val teleporter = kit.player.teleporterSystems.single()
        val pad = teleporter.room!!
        val crew = kit.addCrew(kit.player, pad)
        assertTrue(crew.room === pad)
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)

        var snapshot = runtime.snapshot(1)
        val ownRoomId = snapshot.ships.first { it.ownerSeatId == 1 }.rooms.first().id
        val selfTarget = runtime.handleCommand(
            1,
            CoopMessage.Command(19, 1, ownRoomId, 0, CoopCommandKind.TELEPORT_SEND, 0),
        )
        assertFalse(selfTarget.accepted)
        assertEquals(0f, teleporter.ionTimer)

        val enemyRoomId = snapshot.ships.first { it.hostile }.rooms.first().id
        val send = runtime.handleCommand(
            1,
            CoopMessage.Command(20, 1, enemyRoomId, 0, CoopCommandKind.TELEPORT_SEND, 0),
        )
        assertTrue("Enemy teleport order rejected: ${send.reason}", send.accepted)
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        assertTrue(crew.isTeleporting)
        assertTrue(teleporter.ionTimer > 0f)
        val padDamage = runtime.snapshot(1).ships.first { it.ownerSeatId == 1 }
            .rooms.first { it.localRoomId == pad.id }.systemDamage
        assertNotNull(padDamage)
        assertTrue(padDamage!!.ionTimer > 0f)

        repeat(66) { runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND) }
        assertFalse(crew.isTeleporting)
        assertTrue(crew.room.ship !== kit.player)

        teleporter.ionTimer = 0f
        snapshot = runtime.snapshot(1)
        val crewEnemyRoomId = snapshot.ships.first { it.hostile }.rooms
            .first { it.localRoomId == crew.room.id }.id
        val retrieve = runtime.handleCommand(
            1,
            CoopMessage.Command(21, 1, crewEnemyRoomId, 0, CoopCommandKind.TELEPORT_RETRIEVE, 0),
        )
        assertTrue("Retrieve order rejected: ${retrieve.reason}", retrieve.accepted)
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        assertTrue(crew.isTeleporting)
        repeat(66) { runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND) }
        assertTrue(crew.room.ship === kit.player)

        val allyPad = allyTeleporter.room!!
        val guest = kit.addCrew(ally, allyPad)
        kit.player.superShield = 5
        ally.superShield = 5
        kit.state.opponents.filter { it.hostile }.forEach { it.hostile = false }
        assertTrue(kit.state.opponents.none { it.hostile })
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        snapshot = runtime.snapshot(1)
        val friendlyRoomId = snapshot.ships.first { it.ownerSeatId == 1 }.rooms
            .first { it.localRoomId == kit.player.rooms.first().id }.id
        assertEquals(5, kit.player.superShield)
        assertEquals(5, ally.superShield)
        val friendlySend = runtime.handleCommand(
            2,
            CoopMessage.Command(22, 1, friendlyRoomId, 0, CoopCommandKind.TELEPORT_SEND, 0),
        )
        assertTrue("Friendly teleport order rejected: ${friendlySend.reason}", friendlySend.accepted)
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        assertTrue(guest.isTeleporting)
        assertTrue(allyTeleporter.ionTimer > 0f)
        repeat(66) { runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND) }
        assertTrue(guest.room.ship === kit.player)
        assertEquals(AbstractCrew.SlotType.CREW, guest.mode)

        snapshot = runtime.snapshot(1)
        val allyShipId = snapshot.ships.first { it.ownerSeatId == 2 }.id
        val guestSnapshot = snapshot.ships.first { it.ownerSeatId == 1 }.crew
            .single { it.ownerShipId == allyShipId }
        val managedRoom = kit.player.rooms.first { it !== guest.room }
        val managedRoomId = snapshot.ships.first { it.ownerSeatId == 1 }.rooms
            .first { it.localRoomId == managedRoom.id }.id
        val otherSeatMove = runtime.handleCommand(
            1,
            CoopMessage.Command(23, 1, guestSnapshot.id, 0, CoopCommandKind.MOVE_CREW, managedRoomId),
        )
        assertTrue("Receiving captain move order rejected: ${otherSeatMove.reason}", otherSeatMove.accepted)
        assertTrue(guest.pathingTarget?.room === managedRoom)
        val friendlyMove = runtime.handleCommand(
            2,
            CoopMessage.Command(24, 1, guestSnapshot.id, 0, CoopCommandKind.MOVE_CREW, managedRoomId),
        )
        assertTrue("Friendly move order rejected: ${friendlyMove.reason}", friendlyMove.accepted)
        assertTrue(guest.pathingTarget?.room === managedRoom)

        allyTeleporter.ionTimer = 0f
        snapshot = runtime.snapshot(1)
        val guestFriendlyRoomId = snapshot.ships.first { it.ownerSeatId == 1 }.rooms
            .first { it.localRoomId == guest.room.id }.id
        val friendlyRetrieve = runtime.handleCommand(
            2,
            CoopMessage.Command(25, 1, guestFriendlyRoomId, 0, CoopCommandKind.TELEPORT_RETRIEVE, 0),
        )
        assertTrue("Friendly retrieve order rejected: ${friendlyRetrieve.reason}", friendlyRetrieve.accepted)
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        assertTrue(guest.isTeleporting)
        repeat(66) { runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND) }
        assertTrue(guest.room.ship === ally)
        assertEquals(AbstractCrew.SlotType.CREW, guest.mode)
    }

    @Test
    fun boardersCanMoveBetweenEnemyRoomsAndRevealTheInterior() {
        val kit = coopBattleKit()
        val owner = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        val enemy = kit.state.enemy!!
        val boarder = kit.addCrew(
            enemy, enemy.rooms.first(),
            mode = AbstractCrew.SlotType.INTRUDER,
            owner = owner,
        )
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to owner),
        )
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        runtime.snapshot(1)

        val snapshot = runtime.snapshot(1)
        val enemySnapshot = snapshot.ships.single { it.hostile }
        val visibleRoom = enemySnapshot.rooms.single { it.localRoomId == boarder.room.id }
        assertTrue(visibleRoom.visible)
        val alliedSnapshot = snapshot.ships.single { it.ownerSeatId == 2 }
        assertTrue(alliedSnapshot.rooms.all { it.visible })

        val destination = enemy.rooms.first { it !== boarder.room }
        val unrelatedMove = runtime.handleCommand(
            1,
            CoopMessage.Command(
                1, 1, runtime.entityId(boarder), 1, CoopCommandKind.MOVE_CREW, snapshotRoomId(runtime, enemy, destination),
            ),
        )
        assertFalse(unrelatedMove.accepted)
        val move = runtime.handleCommand(
            2,
            CoopMessage.Command(
                2, 2, runtime.entityId(boarder), 1, CoopCommandKind.MOVE_CREW, snapshotRoomId(runtime, enemy, destination),
            ),
        )

        assertTrue("Enemy boarder move rejected: ${move.reason}", move.accepted)
        assertTrue(boarder.pathingTarget?.room === destination)
        val movedSnapshot = runtime.snapshot(1).ships.single { it.hostile }.crew
            .single { it.id == runtime.entityId(boarder) }
        assertEquals(destination.id, movedSnapshot.targetRoomId)
    }

    @Test
    fun shipSnapshotsIncludeSubsystemPowerState() {
        val kit = coopBattleKit()
        val piloting = kit.player.piloting!!
        piloting.damagedEnergyLevels = 1
        val runtime = HeadlessBattleRuntime(kit.state)

        val shipSnapshot = runtime.snapshot(1).ships.single { it.id == runtime.entityId(kit.player) }
        val pilotSnapshot = shipSnapshot.subsystems.single { it.id == runtime.entityId(piloting) }

        assertEquals("pilot", pilotSnapshot.name)
        assertEquals(piloting.energyLevels, pilotSnapshot.maximumPower)
        assertEquals(0, pilotSnapshot.usablePower)
    }

    @Test
    fun ownerAndReceivingCaptainCanCommandVisitingCrewButOthersCannot() {
        val kit = coopBattleKit()
        val owner = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        val observer = kit.state.addHeadlessCoopAlly(3, "PLAYER_SHIP_COOP_TEST")
        val guest = kit.addCrew(kit.player, kit.player.rooms.first(), owner = owner)
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to owner, 3 to observer),
        )
        runtime.snapshot(1)

        val firstDestination = kit.player.rooms.first { it !== guest.room }
        val receivingCaptainMove = runtime.handleCommand(
            1,
            CoopMessage.Command(
                1, 1, runtime.entityId(guest), 1, CoopCommandKind.MOVE_CREW, snapshotRoomId(runtime, kit.player, firstDestination),
            ),
        )
        assertTrue(receivingCaptainMove.accepted)
        assertTrue(guest.pathingTarget?.room === firstDestination)

        val secondDestination = kit.player.rooms.first { it !== guest.room && it !== firstDestination }
        val ownerMove = runtime.handleCommand(
            2,
            CoopMessage.Command(
                2, 2, runtime.entityId(guest), 2, CoopCommandKind.MOVE_CREW, snapshotRoomId(runtime, kit.player, secondDestination),
            ),
        )
        assertTrue(ownerMove.accepted)
        assertTrue(guest.pathingTarget?.room === secondDestination)

        val rejectedDestination = kit.player.rooms.first {
            it !== guest.room && it !== firstDestination && it !== secondDestination
        }
        val observerMove = runtime.handleCommand(
            3,
            CoopMessage.Command(
                3, 3, runtime.entityId(guest), 3, CoopCommandKind.MOVE_CREW, snapshotRoomId(runtime, kit.player, rejectedDestination),
            ),
        )
        assertFalse(observerMove.accepted)
        assertTrue(guest.pathingTarget?.room === secondDestination)

        val crossShipMove = runtime.handleCommand(
            2,
            CoopMessage.Command(
                4, 2, runtime.entityId(guest), 4, CoopCommandKind.MOVE_CREW,
                snapshotRoomId(runtime, owner, owner.rooms.first()),
            ),
        )
        assertFalse(crossShipMove.accepted)
        assertTrue(guest.pathingTarget?.room === secondDestination)

        val mind = MindControl(kit.state.blueprintManager["mind"] as SystemBlueprint)
        guest.mindControlledBy = mind
        val mindControlledMove = runtime.handleCommand(
            2,
            CoopMessage.Command(
                5, 2, runtime.entityId(guest), 5, CoopCommandKind.MOVE_CREW, snapshotRoomId(runtime, kit.player, rejectedDestination),
            ),
        )
        assertFalse(mindControlledMove.accepted)
        assertTrue(guest.pathingTarget?.room === secondDestination)
    }

    @Test
    fun heldMovementOrdersUpdateTargetsWithoutAdvancingCrew() {
        val kit = coopBattleKit()
        val crew = kit.addCrew(kit.player, kit.player.rooms.first())
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player),
        )
        runtime.snapshot(1)
        runtime.setHold(SimulationHold.TACTICAL, true)

        val destination = kit.player.rooms.first { it !== crew.room }
        val startX = crew.shipPixelX
        val startY = crew.shipPixelY
        val move = runtime.handleCommand(
            1,
            CoopMessage.Command(
                1, 1, runtime.entityId(crew), 1, CoopCommandKind.MOVE_CREW, snapshotRoomId(runtime, kit.player, destination),
            ),
        )

        assertTrue(move.accepted)
        assertTrue(crew.pathingTarget?.room === destination)
        assertEquals(0, runtime.advance(1.0))
        assertEquals(startX, crew.shipPixelX, 0.0001f)
        assertEquals(startY, crew.shipPixelY, 0.0001f)
        val heldSnapshot = runtime.snapshot(1).ships.single { !it.hostile }.crew
            .single { it.id == runtime.entityId(crew) }
        assertEquals(destination.id, heldSnapshot.targetRoomId)
    }

    @Test
    fun fleetSensorsUseBestFirstCoverageAndReassignWhenShipsLeave() {
        val kit = coopBattleKit("PLAYER_SHIP_COOP_MULTI_SENSOR_TEST")
        kit.state.updateGameState(0.01f)
        val wingmanOpponent = kit.state.wingmen.single()
        val mainEnemy = kit.state.enemy!!
        val wingman = wingmanOpponent.ship
        kit.addCrew(wingman, wingman.rooms.first())
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_SENSOR_TEST")
        kit.player.sensorSystems[0].energyLevels = 1
        kit.player.sensorSystems[1].energyLevels = 3
        ally.sensorSystems.single().energyLevels = 1
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        // Debug-spawned wingmen can roll an early-turncoat event while the game updates;
        // sensor distribution is what this test is about.
        wingmanOpponent.hostile = true
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)

        var snapshot = runtime.snapshot(1)
        var mainSnapshot = snapshot.ships.single { it.id == runtime.entityId(mainEnemy) }
        var wingmanSnapshot = snapshot.ships.single { it.id == runtime.entityId(wingman) }
        assertEquals(1, mainSnapshot.sensorPower)
        assertEquals(3, wingmanSnapshot.sensorPower)
        assertFalse(mainSnapshot.rooms.any { it.visible })
        assertTrue(wingmanSnapshot.rooms.all { it.visible })

        wingmanOpponent.hostile = false
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)
        snapshot = runtime.snapshot(1)
        mainSnapshot = snapshot.ships.single { it.id == runtime.entityId(mainEnemy) }
        wingmanSnapshot = snapshot.ships.single { it.id == runtime.entityId(wingman) }
        assertEquals(3, mainSnapshot.sensorPower)
        assertEquals(0, wingmanSnapshot.sensorPower)
        assertTrue(mainSnapshot.rooms.all { it.visible })
    }

    @Test
    fun fleetSensorsKeepWatchingPassiveShipsWithFleetBoarders() {
        val kit = coopBattleKit("PLAYER_SHIP_COOP_MULTI_SENSOR_TEST")
        kit.state.updateGameState(0.01f)
        val wingmanOpponent = kit.state.wingmen.single()
        val wingman = wingmanOpponent.ship
        kit.addCrew(wingman, wingman.rooms.first())
        val mainOpponent = kit.state.opponents.single { it.ship === kit.state.enemy }
        val mainEnemy = kit.state.enemy!!
        val owner = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        kit.addCrew(
            mainEnemy, mainEnemy.rooms.first(),
            mode = AbstractCrew.SlotType.INTRUDER,
            owner = owner,
        )
        kit.player.sensorSystems.forEach { it.energyLevels = 2 }
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to owner),
        )

        mainOpponent.hostile = false
        wingmanOpponent.hostile = true
        runtime.advance(1.0 / HeadlessBattleRuntime.TICKS_PER_SECOND)

        val snapshot = runtime.snapshot(1)
        assertEquals(2, snapshot.ships.single { it.id == runtime.entityId(mainEnemy) }.sensorPower)
        assertEquals(2, snapshot.ships.single { it.id == runtime.entityId(wingman) }.sensorPower)
    }

    @Test
    fun fleetLifeformScannerSharesEnemyCrewPositions() {
        val kit = coopBattleKit()
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        ally.augments.add(kit.state.blueprintManager["LIFE_SCANNER"] as AugmentBlueprint)
        ally.cargoUpdated()
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )

        val enemySnapshot = runtime.snapshot(1).ships.single { it.hostile }
        assertTrue(enemySnapshot.lifeformScanned)
    }

    @Test
    fun fleetSlugsShareEnemyCrewPositionsUnlessMindControlled() {
        val kit = coopBattleKit()
        val ally = kit.state.addHeadlessCoopAlly(2, "PLAYER_SHIP_COOP_TEST")
        val enemy = kit.state.enemy!!
        val type = kit.state.blueprintManager["test_crew"] as CrewBlueprint
        val slug = CrewSlug(type, kit.state.animations, enemy.rooms.first(), AbstractCrew.SlotType.INTRUDER)
        enemy.crew.add(slug)
        slug.ownerShip = ally
        slug.jumpTo(enemy.findSpaceForCrew(slug.room, AbstractCrew.SlotType.INTRUDER))
        val runtime = HeadlessBattleRuntime(
            kit.state,
            seatShips = mapOf(1 to kit.player, 2 to ally),
        )

        assertTrue(runtime.snapshot(1).ships.single { it.hostile }.lifeformScanned)

        val mind = MindControl(kit.state.blueprintManager["mind"] as SystemBlueprint)
        slug.mindControlledBy = mind
        assertFalse(runtime.snapshot(1).ships.single { it.hostile }.lifeformScanned)
    }

    @Test
    fun remoteAlliedHullsContributeOwnedCrewToThePlayerCrewList() {
        val kit = coopBattleKit()
        val remote = Ship(
            kit.state.blueprintManager.getShip("PLAYER_SHIP_COOP_TEST"),
            kit.state,
            null,
            null,
            null,
        )
        remote.loadDefaultContents()
        kit.player.coopFleetMember = true
        remote.coopFleetMember = true
        val owned = kit.addCrew(kit.player, kit.player.rooms.first())
        owned.teleportInstantlyTo(remote.rooms.first())
        val guest = kit.addCrew(kit.player, kit.player.rooms[1], owner = remote)
        kit.state.updatePlayerCrew()
        assertFalse(owned in kit.state.playerCrew)
        assertTrue(guest in kit.state.playerCrew)

        kit.state.setCoopTargetingShips(listOf(kit.player, remote), listOf(remote))
        kit.state.updatePlayerCrew()

        assertTrue(owned in kit.state.playerCrew)
    }

    private fun assertInRetargetRange(seconds: Float) {
        assertTrue(seconds >= RandomizedTargetCycle.MIN_RETARGET_SECONDS)
        assertTrue(seconds < RandomizedTargetCycle.MAX_RETARGET_SECONDS)
    }
}

private const val COOP_BLUEPRINTS = """
<FTL>
    <weaponBlueprint name="TEST_COOP_LASER">
        <type>LASER</type>
        <weaponArt>generic_test_weapon</weaponArt>
        <iconImage>dummy_anim</iconImage>
        <image>dummy_anim</image>
    </weaponBlueprint>
    <weaponBlueprint name="TEST_COOP_CHARGE_LASER">
        <type>LASER</type>
        <cooldown>10</cooldown>
        <chargeLevels>3</chargeLevels>
        <weaponArt>generic_test_weapon</weaponArt>
        <iconImage>dummy_anim</iconImage>
        <image>dummy_anim</image>
    </weaponBlueprint>
    <weaponBlueprint name="TEST_COOP_ARTILLERY_LASER">
        <type>LASER</type>
        <cooldown>1</cooldown>
        <damage>1</damage>
        <shots>1</shots>
        <speed>100</speed>
        <power>1</power>
        <weaponArt>generic_test_weapon</weaponArt>
        <iconImage>dummy_anim</iconImage>
        <image>dummy_anim</image>
    </weaponBlueprint>
    <crewBlueprint name="repair">
        <cost>1</cost>
    </crewBlueprint>
    <crewBlueprint name="crystal">
        <cost>1</cost>
    </crewBlueprint>
    <systemBlueprint name="sensors">
        <type>sensors</type>
        <startPower>1</startPower>
        <maxPower>3</maxPower>
        <cost>1</cost>
        <upgradeCost/>
    </systemBlueprint>
    <systemBlueprint name="mind">
        <type>mind</type>
        <startPower>1</startPower>
        <maxPower>3</maxPower>
        <cost>1</cost>
        <upgradeCost/>
    </systemBlueprint>
    <systemBlueprint name="cloaking">
        <type>cloaking</type>
        <startPower>1</startPower>
        <maxPower>3</maxPower>
        <cost>1</cost>
        <upgradeCost/>
    </systemBlueprint>
    <systemBlueprint name="hacking">
        <type>hacking</type>
        <startPower>1</startPower>
        <maxPower>3</maxPower>
        <cost>1</cost>
        <upgradeCost/>
    </systemBlueprint>
    <augBlueprint name="LIFE_SCANNER">
        <cost>10</cost>
        <stackable>false</stackable>
    </augBlueprint>
    <systemBlueprint name="drones">
        <type>drones</type>
        <startPower>1</startPower>
        <maxPower>1</maxPower>
        <cost>1</cost>
        <upgradeCost/>
    </systemBlueprint>
    <systemBlueprint name="teleporter">
        <type>teleporter</type>
        <startPower>1</startPower>
        <maxPower>1</maxPower>
        <cost>1</cost>
        <upgradeCost/>
    </systemBlueprint>
    <systemBlueprint name="artillery">
        <type>artillery</type>
        <startPower>1</startPower>
        <maxPower>1</maxPower>
        <cost>1</cost>
        <upgradeCost/>
    </systemBlueprint>
    <droneBlueprint name="DRONE_HACKING">
        <type>HACKING</type>
        <power>0</power>
        <speed>500</speed>
    </droneBlueprint>
    <droneBlueprint name="TEST_COOP_REPAIR">
        <type>REPAIR</type>
        <power>1</power>
    </droneBlueprint>
    <droneBlueprint name="TEST_COOP_SHIP_REPAIR">
        <type>SHIP_REPAIR</type>
        <power>1</power>
        <speed>5</speed>
        <droneImage>test_ship_repair</droneImage>
    </droneBlueprint>
    <droneBlueprint name="TEST_COOP_COMBAT">
        <type>COMBAT</type>
        <power>1</power>
        <speed>20</speed>
        <droneImage>test_combat</droneImage>
        <weaponBlueprint>TEST_COOP_LASER</weaponBlueprint>
    </droneBlueprint>
    <shipBlueprint name="PLAYER_SHIP_COOP_TEST" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <weapons power="3" max="3" room="3"/>
            <drones power="1" max="1" room="4"/>
        </systemList>
        <weaponList count="1" missiles="0">
            <weapon name="TEST_COOP_LASER"/>
        </weaponList>
    </shipBlueprint>
    <shipBlueprint name="PLAYER_SHIP_COOP_CHARGE_TEST" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <weapons power="3" max="3" room="3"/>
        </systemList>
        <weaponList count="1" missiles="0">
            <weapon name="TEST_COOP_CHARGE_LASER"/>
        </weaponList>
    </shipBlueprint>
    <shipBlueprint name="PLAYER_SHIP_COOP_TELEPORT_TEST" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <weapons power="3" max="3" room="3"/>
            <drones power="1" max="1" room="4"/>
            <teleporter power="1" max="1" room="5"/>
        </systemList>
        <weaponList count="1" missiles="0">
            <weapon name="TEST_COOP_LASER"/>
        </weaponList>
    </shipBlueprint>
    <shipBlueprint name="PLAYER_SHIP_COOP_MIND_TEST" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <mind power="1" max="3" room="3"/>
        </systemList>
    </shipBlueprint>
    <shipBlueprint name="PLAYER_SHIP_COOP_CLOAK_TEST" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <cloaking power="1" max="3" room="3"/>
        </systemList>
    </shipBlueprint>
    <shipBlueprint name="PLAYER_SHIP_COOP_HACK_TEST" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <weapons power="1" max="1" room="3"/>
            <hacking power="1" max="3" room="5"/>
        </systemList>
    </shipBlueprint>
    <shipBlueprint name="COOP_CLOAK_ENEMY_SHIP" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <cloaking power="1" max="3" room="3"/>
        </systemList>
    </shipBlueprint>
    <shipBlueprint name="COOP_ARMED_ENEMY_SHIP" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <weapons power="1" max="1" room="3"/>
        </systemList>
        <weaponList count="1" missiles="0">
            <weapon name="TEST_COOP_LASER"/>
        </weaponList>
    </shipBlueprint>
    <shipBlueprint name="COOP_MIND_ENEMY_SHIP" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <mind power="1" max="3" room="3"/>
        </systemList>
    </shipBlueprint>
    <shipBlueprint name="COOP_ARTILLERY_ENEMY_SHIP" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <artillery power="1" max="1" room="4" weapon="TEST_COOP_ARTILLERY_LASER"/>
            <artillery power="1" max="1" room="5" weapon="TEST_COOP_ARTILLERY_LASER"/>
        </systemList>
    </shipBlueprint>
    <shipBlueprint name="COOP_DRONE_ENEMY_SHIP" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <droneSlots>1</droneSlots>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <drones power="1" max="1" room="4"/>
        </systemList>
        <xftlDrone name="TEST_COOP_COMBAT"/>
        <droneList count="1" drones="5">
            <drone name="TEST_COOP_COMBAT"/>
        </droneList>
    </shipBlueprint>
    <shipBlueprint name="COOP_TELEPORT_ENEMY_SHIP" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <teleporter power="1" max="1" room="5"/>
        </systemList>
    </shipBlueprint>
    <shipBlueprint name="PLAYER_SHIP_COOP_SENSOR_TEST" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <shipSize>2</shipSize>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <weapons power="3" max="3" room="3"/>
            <drones power="1" max="1" room="4"/>
            <sensors power="3" room="5"/>
        </systemList>
        <weaponList count="1" missiles="0">
            <weapon name="TEST_COOP_LASER"/>
        </weaponList>
    </shipBlueprint>
    <shipBlueprint name="PLAYER_SHIP_COOP_MULTI_SENSOR_TEST" layout="test_ship" img="test_ship">
        <health amount="30"/>
        <maxPower amount="30"/>
        <shipSize>2</shipSize>
        <systemList>
            <oxygen power="1" max="1" room="0"/>
            <pilot power="1" max="1" room="1"/>
            <engines power="1" max="1" room="2"/>
            <weapons power="3" max="3" room="3"/>
            <sensors power="3" room="4"/>
            <sensors power="3" room="5"/>
        </systemList>
        <weaponList count="1" missiles="0">
            <weapon name="TEST_COOP_LASER"/>
        </weaponList>
    </shipBlueprint>
</FTL>
"""

private val COOP_CREW_ANIMATION_NAMES =
    listOf("portrait", "repair", "death_right", "teleport", "power_up", "power_down") +
            listOf("up", "down", "left", "right").flatMap { dir ->
                listOf("shoot", "walk", "punch", "type", "fire").map { "${it}_$dir" }
            }

private val COOP_ANIMATIONS = (
        COOP_CREW_ANIMATION_NAMES.map { "repair_$it" } +
                COOP_CREW_ANIMATION_NAMES.map { "crystal_$it" } +
                listOf("fire_large", "drone_hack_fly", "drone_hack_land", "drone_hack_extend", "explosion_random", "explosion_missile1")
        ).joinToString("\n", "<FTL>\n", "\n</FTL>") {
        """<anim name="$it"><sheet>dummy_sheet</sheet><desc length="1" x="0" y="0"/><time>1</time></anim>"""
    }

private const val COOP_EVENTS = """
<FTL>
    <ship name="COOP_TARGET_ENEMY" blueprint="TEST_SHIP"/>
    <ship name="COOP_SURRENDER_ENEMY" blueprint="TEST_SHIP">
        <surrender chance="0" min="4" max="4">
            <text>They surrender.</text>
            <choice><text>Accept.</text><event><text>Accepted.</text><ship hostile="false"/></event></choice>
        </surrender>
    </ship>
    <ship name="COOP_CLOAK_ENEMY" blueprint="COOP_CLOAK_ENEMY_SHIP"/>
    <ship name="COOP_ARMED_ENEMY" blueprint="COOP_ARMED_ENEMY_SHIP"/>
    <ship name="COOP_ARTILLERY_ENEMY" blueprint="COOP_ARTILLERY_ENEMY_SHIP"/>
    <ship name="COOP_DRONE_ENEMY" blueprint="COOP_DRONE_ENEMY_SHIP"/>
    <ship name="COOP_TELEPORT_ENEMY" blueprint="COOP_TELEPORT_ENEMY_SHIP"/>
    <ship name="COOP_MIND_ENEMY" blueprint="COOP_MIND_ENEMY_SHIP"/>
</FTL>
"""
