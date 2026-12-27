/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import com.mozgobolt.core.assertInstantMatchesPostgresPrecision
import com.mozgobolt.core.data.idempotency.IdempotencyStatus
import com.mozgobolt.core.data.idempotency.database.IdempotencyKeysTable
import com.mozgobolt.core.explainAnalyzeBuffers
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.companyFavorite.data.database.CompanyFavoritesTable
import com.mozgobolt.feature.companyFavorite.data.repository.CompanyFavoriteRepositoryI
import com.mozgobolt.feature.user.data.database.RefreshTokensTable
import com.mozgobolt.feature.user.data.database.UserMfaRecoveryCodesTable
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationsTable
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationPartitionMaintenance
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SchemaV1RealDatabaseTest {
    private object TimestamptzProbeTable : Table("timestamptz_probe") {
        val id = integer("id")
        val recordedAt = timestamptz("recorded_at")
        val optionalAt = timestamptz("optional_at").nullable()
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `InstantTimestamptzColumnType round-trips identically across PostgreSQL session timezones`() {
        skipIfNoDocker()

        withDefaultTimeZone("America/New_York") {
            withMigratedDatabase { _, _, tx ->
                val dstSpringForward = Instant.parse("2026-03-08T07:30:00.123456Z")
                val dstFallBack = Instant.parse("2026-11-01T05:30:00.654321Z")

                tx.transactional {
                    execStatement(
                        """
                        CREATE TEMP TABLE timestamptz_probe (
                            id INT PRIMARY KEY,
                            recorded_at TIMESTAMPTZ NOT NULL,
                            optional_at TIMESTAMPTZ NULL
                        ) ON COMMIT DROP
                        """.trimIndent(),
                    )

                    execStatement("SET LOCAL TimeZone = 'America/New_York'")
                    insertTimestamptzProbeRow(id = 1, recorded = dstSpringForward, optional = null)
                    val nyClock = PostgresDatabaseClock.now()

                    execStatement("SET LOCAL TimeZone = 'Asia/Tokyo'")
                    insertTimestamptzProbeRow(id = 2, recorded = dstFallBack, optional = dstSpringForward)
                    val tokyoReadOne = readTimestamptzProbeRow(id = 1)

                    assertInstantMatchesPostgresPrecision(dstSpringForward, tokyoReadOne.first)
                    assertNull(tokyoReadOne.second)

                    execStatement("SET LOCAL TimeZone = 'UTC'")
                    val utcReadTwo = readTimestamptzProbeRow(id = 2)
                    val utcClock = PostgresDatabaseClock.now()

                    assertInstantMatchesPostgresPrecision(dstFallBack, utcReadTwo.first)
                    assertInstantMatchesPostgresPrecision(dstSpringForward, requireNotNull(utcReadTwo.second))
                    assertTrue(
                        Duration.between(nyClock, utcClock).abs() < Duration.ofSeconds(5),
                        "clock_timestamp() must agree across session timezones: NY=$nyClock, UTC=$utcClock",
                    )
                }
            }
        }
    }

    @Test
    fun `reserveTelemetrySequences preserves clock_timestamp instant in non-UTC PostgreSQL session`() {
        skipIfNoDocker()

        withMigratedDatabase { _, _, tx ->
            val assignmentRepo = VehicleAssignmentRepositoryI()
            val assignmentId =
                tx.transactional {
                    val company = CompanyRepositoryI().create(name = "Shift Co", inviteCode = "SHFT1234")
                    val vehicle = requireNotNull(VehicleRepositoryI().create(company.id, "Shift Truck", "SHFT-1"))
                    val assignment =
                        requireNotNull(
                            assignmentRepo.startAssignment(
                                vehicleId = vehicle.id,
                                vendorUserId = 1,
                                startedAt = PostgresDatabaseClock.now(),
                            ),
                        )
                    assignment.id
                }

            val sessionFamilyId = UUID.randomUUID().toString()
            tx.transactional {
                execStatement("SET LOCAL TIME ZONE 'America/New_York'")
                val dbClockBefore = PostgresDatabaseClock.now()
                val reservation =
                    requireNotNull(
                        assignmentRepo.reserveTelemetrySequences(
                            assignmentId = assignmentId,
                            vendorUserId = 1,
                            sessionFamilyId = sessionFamilyId,
                            pointCount = 3,
                        ),
                    )
                assertEquals(1L, reservation.firstSequence)
                assertTrue(
                    Duration.between(dbClockBefore, reservation.receivedAt).abs() < Duration.ofSeconds(5),
                    "Expected reservation.receivedAt=${reservation.receivedAt} near dbClockBefore=$dbClockBefore",
                )

                val nyPersisted = queryAssignmentLastTelemetryAt(assignmentId)
                assertInstantMatchesPostgresPrecision(reservation.receivedAt, nyPersisted)

                execStatement("SET LOCAL TIME ZONE 'UTC'")
                val utcPersisted = queryAssignmentLastTelemetryAt(assignmentId)
                assertInstantMatchesPostgresPrecision(reservation.receivedAt, utcPersisted)
            }
        }
    }

    @Test
    fun `V1 enforces length CHECKs, case-insensitive email uniqueness, and composite company_favorites PK`() {
        skipIfNoDocker()

        withMigratedDatabase { _, _, tx ->
            val tooLongInviteFailure =
                assertFails {
                    tx.transactional {
                        execStatement(
                            """
                            INSERT INTO companies ("name", invite_code, created_at)
                            VALUES ('Valid Name', '123456789', now())
                            """.trimIndent(),
                        )
                    }
                }
            assertSqlState(tooLongInviteFailure, "23514")

            val tooLongUserNameFailure =
                assertFails {
                    tx.transactional {
                        execStatement(
                            """
                            INSERT INTO users (email, "name", password_hash, "role")
                            VALUES ('length-check@example.com', repeat('x', 101), 'unused', 'BUYER')
                            """.trimIndent(),
                        )
                    }
                }
            assertSqlState(tooLongUserNameFailure, "23514")

            tx.transactional {
                val now = Instant.now()
                IdempotencyKeysTable.insert { row ->
                    row[principalScope] = "anon"
                    row[httpMethod] = "POST"
                    row[routeTemplate] = "/api/v1/test"
                    row[idempotencyKey] = "empty-allowed-${UUID.randomUUID()}"
                    row[requestHash] = ""
                    row[status] = IdempotencyStatus.COMPLETED
                    row[statusCode] = 200
                    row[responseBody] = ""
                    row[responseHeaders] = "{}"
                    row[createdAt] = now
                    row[expiresAt] = now.plusSeconds(3600)
                }
            }

            val invalidStatusFailure =
                assertFails {
                    tx.transactional {
                        execStatement(
                            """
                            INSERT INTO idempotency_keys (
                                principal_scope, http_method, route_template, idempotency_key,
                                request_hash, status, status_code, response_body, expires_at
                            )
                            VALUES ('anon', 'POST', '/api/v1/test', 'bad-status', '', 'INVALID', 200, '', now())
                            """.trimIndent(),
                        )
                    }
                }
            assertSqlState(invalidStatusFailure, "23514")

            val vehicleVersionCompanyId =
                tx.transactional {
                    queryLong(
                        """
                        INSERT INTO companies ("name", invite_code, created_at)
                        VALUES ('Version Check Parent Co', 'VER00002', now())
                        RETURNING id
                        """.trimIndent(),
                    )
                }
            val nonPositiveVersionFailures =
                listOf(
                    """
                    INSERT INTO users (email, "name", password_hash, "role", version)
                    VALUES ('v0@example.com', 'Version Zero', 'unused', 'BUYER', 0)
                    """.trimIndent(),
                    """
                    INSERT INTO companies ("name", invite_code, created_at, version)
                    VALUES ('Version Zero Co', 'VER00001', now(), 0)
                    """.trimIndent(),
                    """
                    INSERT INTO vehicles (company_id, created_at, version, "label", license_plate)
                    VALUES ($vehicleVersionCompanyId, now(), 0, 'Zero Version Van', 'VER-000')
                    """.trimIndent(),
                )
            nonPositiveVersionFailures.forEach { sql ->
                assertSqlState(assertFails { tx.transactional { execStatement(sql) } }, "23514")
            }

            insertUser(tx, email = "CaseCheck@Example.com", name = "First User")
            val duplicateCaseEmailFailure =
                assertFails {
                    insertUser(tx, email = "casecheck@example.com", name = "Second User")
                }
            assertSqlState(duplicateCaseEmailFailure, "23505")

            assertCompanyFavoritesCompositePk(tx)
            assertEnumCheckConstraints(tx)
        }
    }

    private suspend fun assertEnumCheckConstraints(tx: TransactionalRunner) {
        val companyId =
            tx.transactional {
                CompanyRepositoryI().create(name = "Enum Check Co", inviteCode = "ENUM0001").id
            }
        val badMembershipRoleFailure =
            assertFails {
                tx.transactional {
                    execStatement(
                        """
                        INSERT INTO company_memberships (company_id, user_id, joined_at, "role")
                        VALUES ($companyId, 1, now(), 'OWNER')
                        """.trimIndent(),
                    )
                }
            }
        assertSqlState(badMembershipRoleFailure, "23514")

        val badSyncEntityFailure =
            assertFails {
                tx.transactional {
                    execStatement(
                        """
                        INSERT INTO sync_events (user_id, entity_id, occurred_at, entity_type, operation)
                        VALUES (1, 1, now(), 'UNKNOWN_ENTITY', 'UPSERT')
                        """.trimIndent(),
                    )
                }
            }
        assertSqlState(badSyncEntityFailure, "23514")

        val badSyncOpFailure =
            assertFails {
                tx.transactional {
                    execStatement(
                        """
                        INSERT INTO sync_events (user_id, entity_id, occurred_at, entity_type, operation)
                        VALUES (1, 1, now(), 'COMPANY', 'ARCHIVE')
                        """.trimIndent(),
                    )
                }
            }
        assertSqlState(badSyncOpFailure, "23514")
    }

    @Test
    fun `vehicle_locations partitions weekly without DEFAULT, prunes, uses indexes, and drops expired`() {
        skipIfNoDocker()

        withMigratedDatabase { dataSource, _, tx ->
            val defaultPartitionCount =
                tx.transactional {
                    queryLong(
                        """
                        SELECT COUNT(*)
                        FROM pg_inherits AS inh
                        INNER JOIN pg_class AS child ON child.oid = inh.inhrelid
                        WHERE inh.inhparent = 'vehicle_locations'::regclass
                          AND pg_get_expr(child.relpartbound, child.oid) = 'DEFAULT'
                        """.trimIndent(),
                    )
                }
            assertEquals(0L, defaultPartitionCount, "DEFAULT partition must not exist")

            val now = Instant.now()
            assertEquals(
                0,
                VehicleLocationPartitionMaintenance.ensurePartitions(dataSource),
                "V1 already pre-created initial weekly partitions around now()",
            )
            assertEquals(
                0,
                VehicleLocationPartitionMaintenance.ensurePartitions(dataSource, anchor = now),
                "V1 already pre-created initial weekly partitions",
            )

            val expiredTs = now.minus(Duration.ofDays(42))
            val recentTs = now
            val expectedExpiredPartition = partitionNameFor(expiredTs)
            val expectedRecentPartition = partitionNameFor(recentTs)

            val vehicleId =
                tx.transactional {
                    val company = CompanyRepositoryI().create(name = "Partition Co", inviteCode = "PART1234")
                    requireNotNull(VehicleRepositoryI().create(company.id, "Partition Truck", "PART-1")).id
                }

            seedPartitionedLocations(tx, vehicleId, expiredTs, recentTs)
            assertOutOfRangeInsertRejectedWithoutDefaultPartition(tx, vehicleId)
            assertPartitionRouting(tx, expectedExpiredPartition, expectedRecentPartition)
            assertPartitionPruningAndIndexes(tx, vehicleId, recentTs, expectedRecentPartition, expectedExpiredPartition)
            assertExpiredPartitionDropped(
                dataSource = dataSource,
                tx = tx,
                now = now,
                expectedExpiredPartition = expectedExpiredPartition,
                expectedRecentPartition = expectedRecentPartition,
                recentTs = recentTs,
            )
        }
    }

    @Test
    fun `dropExpiredPartitions recovers interrupted DETACH PARTITION CONCURRENTLY via FINALIZE`() {
        skipIfNoDocker()

        withMigratedDatabase { dataSource, _, tx ->
            val now = Instant.now()
            val expiredTs = now.minus(Duration.ofDays(42))
            val expectedExpiredPartition = partitionNameFor(expiredTs)
            val retentionCutoff = now.minus(Duration.ofDays(35))

            tx.transactional {
                execSingleRow(
                    sql = "SELECT ensure_vehicle_locations_partition_for(?)",
                    args = listOf(InstantTimestamptzColumnType() to expiredTs),
                )
            }

            val beforePending = tx.transactional { queryExpiredPartitions(retentionCutoff) }
            assertTrue(
                expectedExpiredPartition to false in beforePending,
                "Expected $expectedExpiredPartition with detach_pending = false, got $beforePending",
            )

            triggerPendingDetach(dataSource, expectedExpiredPartition)

            val whilePending = tx.transactional { queryExpiredPartitions(retentionCutoff) }
            assertTrue(
                expectedExpiredPartition to true in whilePending,
                "Expected $expectedExpiredPartition with detach_pending = true, got $whilePending",
            )

            val dropped =
                VehicleLocationPartitionMaintenance.dropExpiredPartitions(
                    dataSource = dataSource,
                    retentionCutoff = retentionCutoff,
                )
            assertTrue(
                expectedExpiredPartition in dropped,
                "Expected $expectedExpiredPartition to be finalized and dropped, got $dropped",
            )
            val remainingRelCount =
                tx.transactional {
                    queryLong(
                        "SELECT COUNT(*) FROM pg_class WHERE relname = ?",
                        args = listOf(VarCharColumnType() to expectedExpiredPartition),
                    )
                }
            assertEquals(0L, remainingRelCount)
        }
    }

    @Test
    fun `V1 catalog sets reloptions, external TOAST storage, extended stats, FK indexes, IDENTITY, and TIMESTAMPTZ`() {
        skipIfNoDocker()

        withMigratedDatabase { _, _, tx ->
            tx.transactional {
                assertHotTableReloptions()
                assertExternalToastStorage()
                assertExtendedStatistics()
                assertRequiredIndexes()
                assertModernColumnTypes()
            }
        }
    }

    private fun insertTimestamptzProbeRow(
        id: Int,
        recorded: Instant,
        optional: Instant?,
    ) {
        TimestamptzProbeTable.insert { row ->
            row[TimestamptzProbeTable.id] = id
            row[recordedAt] = recorded
            row[optionalAt] = optional
        }
    }

    private fun readTimestamptzProbeRow(id: Int): Pair<Instant, Instant?> =
        TimestamptzProbeTable
            .select(TimestamptzProbeTable.recordedAt, TimestamptzProbeTable.optionalAt)
            .where { TimestamptzProbeTable.id eq id }
            .single()
            .let { row -> row[TimestamptzProbeTable.recordedAt] to row[TimestamptzProbeTable.optionalAt] }

    private suspend fun insertUser(
        tx: TransactionalRunner,
        email: String,
        name: String,
    ) {
        tx.transactional {
            UsersTable.insert { row ->
                row[UsersTable.email] = email
                row[UsersTable.name] = name
                row[passwordHash] = UUID.randomUUID().toString()
                row[role] = UserRole.BUYER
            }
        }
    }

    private suspend fun assertCompanyFavoritesCompositePk(tx: TransactionalRunner) {
        val favoriteColumns =
            tx.transactional {
                queryStrings(
                    """
                    SELECT column_name
                    FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'company_favorites'
                    ORDER BY ordinal_position
                    """.trimIndent(),
                )
            }
        assertEquals(listOf("user_id", "company_id", "created_at"), favoriteColumns)

        val companyId =
            tx.transactional {
                CompanyRepositoryI().create(name = "Favorite Target", inviteCode = "FAV12345").id
            }
        val favoriteRepo = CompanyFavoriteRepositoryI()
        val inserted = tx.transactional { favoriteRepo.addIfAbsent(userId = 1L, companyId = companyId) }
        assertNotNull(inserted)
        assertEquals(1L, inserted.userId)
        assertEquals(companyId, inserted.companyId)
        assertNull(tx.transactional { favoriteRepo.addIfAbsent(userId = 1L, companyId = companyId) })

        val duplicateFavoriteFailure =
            assertFails {
                insertFavoriteRow(tx, userId = 1L, companyId = companyId)
            }
        assertSqlState(duplicateFavoriteFailure, "23505")
    }

    private suspend fun insertFavoriteRow(
        tx: TransactionalRunner,
        userId: Long,
        companyId: Long,
    ) {
        tx.transactional {
            CompanyFavoritesTable.insert { row ->
                row[CompanyFavoritesTable.userId] = userId
                row[CompanyFavoritesTable.companyId] = companyId
                row[createdAt] = Instant.now()
            }
        }
    }

    private suspend fun seedPartitionedLocations(
        tx: TransactionalRunner,
        vehicleId: Long,
        expiredTs: Instant,
        recentTs: Instant,
    ) {
        val locationRepo = VehicleLocationRepositoryI()
        tx.transactional {
            execSingleRow(
                sql = "SELECT ensure_vehicle_locations_partition_for(?)",
                args = listOf(InstantTimestamptzColumnType() to expiredTs),
            )
            locationRepo.insertAll(
                listOf(
                    VehicleLocationUpdate(
                        vehicleId = vehicleId,
                        vendorUserId = 1,
                        latitude = 47.4979,
                        longitude = 19.0402,
                        recordedAt = expiredTs,
                        receivedAt = expiredTs,
                        cellId = CellId("891e204088fffff"),
                    ),
                    VehicleLocationUpdate(
                        vehicleId = vehicleId,
                        vendorUserId = 1,
                        latitude = 47.5001,
                        longitude = 19.0501,
                        recordedAt = recentTs,
                        receivedAt = recentTs,
                        cellId = CellId("891e204088fffff"),
                    ),
                ),
            )
        }
    }

    private suspend fun assertPartitionRouting(
        tx: TransactionalRunner,
        expectedExpiredPartition: String,
        expectedRecentPartition: String,
    ) {
        val partitionRouting =
            tx.transactional {
                queryStringPairs(
                    """
                    SELECT idempotency_key, tableoid::regclass::text
                    FROM vehicle_locations
                    ORDER BY received_at ASC
                    """.trimIndent(),
                )
            }
        assertEquals(2, partitionRouting.size)
        assertEquals(expectedExpiredPartition, partitionRouting[0].second)
        assertEquals(expectedRecentPartition, partitionRouting[1].second)
    }

    private suspend fun assertPartitionPruningAndIndexes(
        tx: TransactionalRunner,
        vehicleId: Long,
        recentTs: Instant,
        expectedRecentPartition: String,
        expectedExpiredPartition: String,
    ) {
        tx.transactional {
            execStatement("ANALYZE vehicle_locations")

            val windowStart = recentTs.minus(Duration.ofHours(1))
            val windowEnd = recentTs.plus(Duration.ofHours(1))
            val pruningPlan =
                explainAnalyzeBuffers(
                    sql = "SELECT id FROM vehicle_locations WHERE received_at >= ? AND received_at < ?",
                    args =
                        listOf(
                            InstantTimestamptzColumnType() to windowStart,
                            InstantTimestamptzColumnType() to windowEnd,
                        ),
                ).joinToString(separator = "\n")
            assertTrue(
                expectedRecentPartition in pruningPlan,
                "Expected plan to scan $expectedRecentPartition:\n$pruningPlan",
            )
            assertFalse(
                expectedExpiredPartition in pruningPlan,
                "Expected partition pruning to exclude $expectedExpiredPartition:\n$pruningPlan",
            )

            execStatement("SET LOCAL enable_seqscan = off")
            val fkIndexPlan =
                explainAnalyzeBuffers(
                    sql = "SELECT id FROM vehicle_locations WHERE vehicle_id = ?",
                    args = listOf(LongColumnType() to vehicleId),
                ).joinToString(separator = "\n")
            assertTrue(
                "Index" in fkIndexPlan && "Seq Scan" !in fkIndexPlan,
                "Expected FK index scan on vehicle_locations.vehicle_id:\n$fkIndexPlan",
            )

            execStatement("SET LOCAL enable_indexscan = off")
            execStatement("SET LOCAL enable_indexonlyscan = off")
            val brinIndexPlan =
                explainAnalyzeBuffers(
                    sql = "SELECT id FROM vehicle_locations WHERE received_at >= ? AND received_at < ?",
                    args =
                        listOf(
                            InstantTimestamptzColumnType() to windowStart,
                            InstantTimestamptzColumnType() to windowEnd,
                        ),
                ).joinToString(separator = "\n")
            assertTrue(
                "Bitmap Index Scan" in brinIndexPlan && "Seq Scan" !in brinIndexPlan,
                "Expected indexed bitmap scan on vehicle_locations.received_at:\n$brinIndexPlan",
            )
            val childBrinIndexDefs =
                queryStrings(
                    """
                    SELECT indexdef
                    FROM pg_indexes
                    WHERE schemaname = 'public'
                      AND tablename = ?
                      AND indexdef LIKE '%USING brin%'
                    """.trimIndent(),
                    args = listOf(VarCharColumnType() to expectedRecentPartition),
                )
            assertEquals(
                1,
                childBrinIndexDefs.size,
                "Child partition $expectedRecentPartition must inherit BRIN index",
            )
            val childBrinIndexDef = childBrinIndexDefs.single()
            assertTrue(
                "USING brin (received_at timestamptz_minmax_multi_ops)" in childBrinIndexDef,
                "Expected minmax_multi_ops BRIN operator class in $childBrinIndexDef",
            )
            assertTrue(
                "autosummarize='on'" in childBrinIndexDef || "autosummarize=on" in childBrinIndexDef,
                "Expected autosummarize=on in $childBrinIndexDef",
            )
        }
    }

    private suspend fun assertExpiredPartitionDropped(
        dataSource: DataSource,
        tx: TransactionalRunner,
        now: Instant,
        expectedExpiredPartition: String,
        expectedRecentPartition: String,
        recentTs: Instant,
    ) {
        val retentionCutoff = now.minus(Duration.ofDays(35))
        val expiredBeforeDrop = tx.transactional { queryExpiredPartitions(retentionCutoff) }
        assertTrue(
            expectedExpiredPartition to false in expiredBeforeDrop,
            "Expected $expectedExpiredPartition with detach_pending = false, got $expiredBeforeDrop",
        )

        val dropped =
            VehicleLocationPartitionMaintenance.dropExpiredPartitions(
                dataSource = dataSource,
                retentionCutoff = retentionCutoff,
            )
        assertTrue(
            expectedExpiredPartition in dropped,
            "Expected $expectedExpiredPartition to be dropped, got $dropped",
        )
        assertFalse(expectedRecentPartition in dropped)

        val expiredExistsAfterDrop =
            tx.transactional {
                queryLong(
                    "SELECT COUNT(*) FROM pg_class WHERE relname = ?",
                    args = listOf(VarCharColumnType() to expectedExpiredPartition),
                )
            }
        assertEquals(0L, expiredExistsAfterDrop)

        val remainingLocations =
            tx.transactional {
                VehicleLocationsTable
                    .select(VehicleLocationsTable.receivedAt)
                    .map { it[VehicleLocationsTable.receivedAt] }
            }
        assertEquals(1, remainingLocations.size)
        assertInstantMatchesPostgresPrecision(recentTs, remainingLocations.single())
    }

    private fun assertHotTableReloptions() {
        val hotTables =
            listOf(
                "users",
                "vehicle_assignments",
                "proximity_notifications",
                "user_email_outbox",
                "sync_hint_outbox",
                "vehicle_location_history_outbox",
            )
        hotTables.forEach { tableName ->
            val options =
                queryStrings(
                    sql =
                        """
                        SELECT unnest(reloptions)
                        FROM pg_class
                        WHERE relname = ? AND relnamespace = 'public'::regnamespace
                        """.trimIndent(),
                    args = listOf(VarCharColumnType() to tableName),
                ).toSet()
            assertTrue("fillfactor=80" in options, "$tableName missing fillfactor=80: $options")
            assertTrue(
                "autovacuum_vacuum_scale_factor=0.05" in options,
                "$tableName missing autovacuum_vacuum_scale_factor=0.05: $options",
            )
            assertTrue(
                "autovacuum_analyze_scale_factor=0.02" in options,
                "$tableName missing autovacuum_analyze_scale_factor=0.02: $options",
            )
            assertTrue("vacuum_truncate=off" in options, "$tableName missing vacuum_truncate=off: $options")
        }
    }

    private fun assertExternalToastStorage() {
        val externalStorageCols =
            queryStringPairs(
                """
                SELECT c.relname, a.attstorage::text
                FROM pg_attribute AS a
                INNER JOIN pg_class AS c ON c.oid = a.attrelid
                WHERE c.relnamespace = 'public'::regnamespace
                  AND (
                      (c.relname = 'user_email_outbox' AND a.attname = 'encrypted_token')
                      OR (c.relname = 'device_installations' AND a.attname = 'installation_id')
                  )
                ORDER BY c.relname
                """.trimIndent(),
            )
        assertEquals(
            listOf("device_installations" to "e", "user_email_outbox" to "e"),
            externalStorageCols,
        )
    }

    private fun assertExtendedStatistics() {
        val statsNames =
            queryStrings(
                """
                SELECT stxname
                FROM pg_statistic_ext
                WHERE stxnamespace = 'public'::regnamespace
                ORDER BY stxname
                """.trimIndent(),
            )
        assertTrue("vehicle_assignments_vehicle_vendor_ended_stats" in statsNames)
        assertTrue("proximity_notifications_buyer_saved_vehicle_stats" in statsNames)
    }

    private fun assertRequiredIndexes() {
        val indexNames =
            queryStrings(
                """
                SELECT indexname
                FROM pg_indexes
                WHERE schemaname = 'public'
                """.trimIndent(),
            ).toSet()
        listOf(
            "vehicle_locations_vehicle_id_idx",
            "vehicle_locations_vendor_user_id_idx",
            "vehicle_locations_unassigned_recorded_at_idx",
            "vehicle_location_history_outbox_vehicle_id_idx",
            "vehicle_location_history_outbox_vendor_user_id_idx",
            "sync_hint_outbox_user_id_idx",
            "users_email_lower_unique",
            "vehicle_locations_received_at_brin_idx",
            "idx_idempotency_keys_expires_at",
            "company_memberships_company_id_joined_at_id",
            "company_memberships_user_id_joined_at_id",
            "user_saved_locations_user_id_id",
            "vehicles_company_id_active_id_idx",
            "sync_events_occurred_at_idx",
        ).forEach { expectedIndex ->
            assertTrue(expectedIndex in indexNames, "Missing expected index $expectedIndex")
        }
    }

    private fun assertModernColumnTypes() {
        assertEquals(
            0L,
            queryLong(
                """
                SELECT COUNT(*)
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name <> 'flyway_schema_history'
                  AND data_type IN ('character varying', 'timestamp without time zone')
                """.trimIndent(),
            ),
            "No VARCHAR or naive TIMESTAMP columns may remain in V1",
        )
        val expectedIdentityTables =
            listOf(
                "companies",
                "company_memberships",
                "consent_records",
                "content_reports",
                "device_installations",
                "email_verification_tokens",
                "erasure_tombstone_ledger",
                "legal_document_versions",
                "legal_hold_records",
                "media_deletion_outbox",
                "password_reset_tokens",
                "proximity_notifications",
                "refresh_tokens",
                "security_audit_log",
                "sync_events",
                "sync_hint_outbox",
                "user_email_outbox",
                "user_mfa_recovery_codes",
                "user_policy_acknowledgements",
                "user_saved_locations",
                "users",
                "vehicle_assignment_pause_intervals",
                "vehicle_assignments",
                "vehicle_location_history_outbox",
                "vehicle_locations",
                "vehicles",
            )
        val actualIdentityTables =
            queryStrings(
                """
                SELECT col.table_name
                FROM information_schema.columns AS col
                INNER JOIN pg_class AS cls
                    ON cls.relname = col.table_name
                   AND cls.relnamespace = 'public'::regnamespace
                WHERE col.table_schema = 'public'
                  AND NOT cls.relispartition
                  AND col.column_name = 'id'
                  AND col.data_type = 'bigint'
                  AND col.is_identity = 'YES'
                  AND col.identity_generation = 'ALWAYS'
                ORDER BY col.table_name
                """.trimIndent(),
            )
        assertEquals(
            expectedIdentityTables,
            actualIdentityTables,
            "All 26 surrogate-PK tables must use BIGINT GENERATED ALWAYS AS IDENTITY",
        )
        val syncEventEntityIdType =
            queryStrings(
                """
                SELECT data_type
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'sync_events'
                  AND column_name = 'entity_id'
                """.trimIndent(),
            ).single()
        assertEquals("bigint", syncEventEntityIdType)
    }

    @Test
    fun `V1 enforces MFA and DPoP columns, CHECKs, recovery-code cascade, and partial index`() {
        skipIfNoDocker()

        withMigratedDatabase { _, _, tx ->
            assertUsersTotpConstraints(tx)
            assertRefreshTokensDpopAndSessionMetadata(tx)
            assertRecoveryCodesSchemaCascadeAndPartialIndex(tx)
            assertNewSecurityAuditEventTypesAccepted(tx)
        }
    }

    private suspend fun assertUsersTotpConstraints(tx: TransactionalRunner) {
        val mfaUserId =
            tx.transactional {
                UsersTable.insertAndGetId { row ->
                    row[email] = "mfa-schema@example.com"
                    row[name] = "MFA Schema User"
                    row[passwordHash] = UUID.randomUUID().toString()
                    row[role] = UserRole.BUYER
                    row[totpSecretEncrypted] = "v2:v1:encrypted-secret"
                    row[totpPendingSecretEncrypted] = "v2:v1:pending-secret"
                    row[totpEnabledAt] = Instant.now()
                    row[lastUsedTotpStep] = 0L
                }.value
            }

        val invalidUpdates =
            listOf(
                "UPDATE users SET totp_secret_encrypted = repeat('x', 513) WHERE id = $mfaUserId",
                "UPDATE users SET totp_pending_secret_encrypted = repeat('x', 513) WHERE id = $mfaUserId",
                "UPDATE users SET totp_secret_encrypted = NULL WHERE id = $mfaUserId",
                "UPDATE users SET last_used_totp_step = -1 WHERE id = $mfaUserId",
            )
        invalidUpdates.forEach { sql ->
            assertSqlState(assertFails { tx.transactional { execStatement(sql) } }, "23514")
        }
    }

    private suspend fun assertRefreshTokensDpopAndSessionMetadata(tx: TransactionalRunner) {
        val now = Instant.now()
        val validDpopJkt = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ"
        assertEquals(43, validDpopJkt.length)
        val insertedLastUsedAt =
            tx.transactional {
                val insertedId =
                    RefreshTokensTable.insertAndGetId { row ->
                        row[userId] = 1L
                        row[token] = UUID.randomUUID().toString()
                        row[familyId] = UUID.randomUUID().toString()
                        row[createdAt] = now
                        row[expiresAt] = now.plusSeconds(3600)
                        row[familyExpiresAt] = now.plusSeconds(7200)
                        row[dpopJkt] = validDpopJkt
                        row[userAgentSummary] = "MozgoboltAndroid/1.0"
                    }.value
                RefreshTokensTable
                    .select(RefreshTokensTable.lastUsedAt)
                    .where { RefreshTokensTable.id eq insertedId }
                    .single()[RefreshTokensTable.lastUsedAt]
            }
        assertNotNull(insertedLastUsedAt)

        val invalidInserts =
            listOf(
                """
                INSERT INTO refresh_tokens (
                    user_id, created_at, expires_at, family_expires_at, token, family_id, dpop_jkt
                )
                VALUES (1, now(), now() + INTERVAL '1 hour', now() + INTERVAL '2 hours', '${UUID.randomUUID()}',
                        '${UUID.randomUUID()}', 'too-short')
                """.trimIndent(),
                """
                INSERT INTO refresh_tokens (
                    user_id, created_at, expires_at, family_expires_at, token, family_id, dpop_jkt
                )
                VALUES (1, now(), now() + INTERVAL '1 hour', now() + INTERVAL '2 hours', '${UUID.randomUUID()}',
                        '${UUID.randomUUID()}', '${"!".repeat(43)}')
                """.trimIndent(),
                """
                INSERT INTO refresh_tokens (
                    user_id, created_at, expires_at, family_expires_at, token, family_id, user_agent_summary
                )
                VALUES (1, now(), now() + INTERVAL '1 hour', now() + INTERVAL '2 hours', '${UUID.randomUUID()}',
                        '${UUID.randomUUID()}', repeat('u', 121))
                """.trimIndent(),
                """
                INSERT INTO refresh_tokens (
                    user_id, created_at, expires_at, family_expires_at, token, family_id, user_agent_summary
                )
                VALUES (1, now(), now() + INTERVAL '1 hour', now() + INTERVAL '2 hours', '${UUID.randomUUID()}',
                        '${UUID.randomUUID()}', E'Bad\nAgent')
                """.trimIndent(),
            )
        invalidInserts.forEach { sql ->
            assertSqlState(assertFails { tx.transactional { execStatement(sql) } }, "23514")
        }
    }

    private suspend fun assertRecoveryCodesSchemaCascadeAndPartialIndex(tx: TransactionalRunner) {
        val targetUserId =
            tx.transactional {
                UsersTable.insertAndGetId { row ->
                    row[email] = "recovery-cascade@example.com"
                    row[name] = "Recovery User"
                    row[passwordHash] = UUID.randomUUID().toString()
                    row[role] = UserRole.BUYER
                }.value
            }

        val hashA = "a".repeat(64)
        val hashB = "b".repeat(64)
        val now = Instant.now()
        tx.transactional {
            UserMfaRecoveryCodesTable.insert { row ->
                row[userId] = targetUserId
                row[codeHash] = hashA
                row[usedAt] = null
                row[createdAt] = now
            }
            UserMfaRecoveryCodesTable.insert { row ->
                row[userId] = targetUserId
                row[codeHash] = hashB
                row[usedAt] = now
                row[createdAt] = now
            }
        }

        val duplicateCodeFailure =
            assertFails {
                tx.transactional {
                    UserMfaRecoveryCodesTable.insert { row ->
                        row[userId] = targetUserId
                        row[codeHash] = hashA
                        row[createdAt] = now
                    }
                }
            }
        assertSqlState(duplicateCodeFailure, "23505")

        val tooLongHashFailure =
            assertFails {
                tx.transactional {
                    execStatement(
                        """
                        INSERT INTO user_mfa_recovery_codes (user_id, code_hash, created_at)
                        VALUES ($targetUserId, repeat('c', 65), now())
                        """.trimIndent(),
                    )
                }
            }
        assertSqlState(tooLongHashFailure, "23514")

        val partialIndexMeta =
            tx.transactional {
                queryStringPairs(
                    """
                    SELECT pg_get_expr(idx.indpred, idx.indrelid), pg_get_indexdef(idx.indexrelid)
                    FROM pg_index AS idx
                    INNER JOIN pg_class AS cls ON cls.oid = idx.indexrelid
                    WHERE cls.relnamespace = 'public'::regnamespace
                      AND cls.relname = 'user_mfa_recovery_codes_unused_user_idx'
                      AND idx.indisvalid
                      AND idx.indisready
                    """.trimIndent(),
                ).singleOrNull()
            }
        val actualPartialIndex = assertNotNull(partialIndexMeta, "Expected valid ready unused recovery code index")
        assertTrue("used_at is null" in actualPartialIndex.first.lowercase(Locale.ROOT))
        assertTrue("ON public.user_mfa_recovery_codes" in actualPartialIndex.second)

        tx.transactional {
            execStatement("SET LOCAL app.rls_scope = 'system'")
            execStatement("DELETE FROM users WHERE id = $targetUserId")
        }
        val remainingCodes =
            tx.transactional {
                queryLong(
                    "SELECT COUNT(*) FROM user_mfa_recovery_codes WHERE user_id = ?",
                    args = listOf(LongColumnType() to targetUserId),
                )
            }
        assertEquals(0L, remainingCodes)
    }

    private suspend fun assertNewSecurityAuditEventTypesAccepted(tx: TransactionalRunner) {
        val newEvents =
            listOf(
                "MFA_SETUP_STARTED",
                "MFA_ENABLED",
                "MFA_DISABLED",
                "MFA_VERIFICATION_FAILED",
                "MFA_RECOVERY_CODE_USED",
                "SESSION_REVOKED",
            )
        tx.transactional {
            newEvents.forEach { eventType ->
                execStatement(
                    """
                    INSERT INTO security_audit_log (actor_user_id, occurred_at, event_type, outcome)
                    VALUES (1, now(), '$eventType', 'SUCCEEDED')
                    """.trimIndent(),
                )
            }
        }
    }

    private suspend fun assertOutOfRangeInsertRejectedWithoutDefaultPartition(
        tx: TransactionalRunner,
        vehicleId: Long,
    ) {
        val outOfRangeTs = Instant.parse("2020-01-01T00:00:00Z")
        val failure =
            assertFails {
                tx.transactional {
                    VehicleLocationRepositoryI().insertAll(
                        listOf(
                            VehicleLocationUpdate(
                                vehicleId = vehicleId,
                                vendorUserId = 1,
                                latitude = 47.4979,
                                longitude = 19.0402,
                                recordedAt = outOfRangeTs,
                                receivedAt = outOfRangeTs,
                                cellId = CellId("891e204088fffff"),
                            ),
                        ),
                    )
                }
            }
        assertSqlState(failure, "23514")
    }

    private fun withDefaultTimeZone(
        zoneId: String,
        block: () -> Unit,
    ) {
        val previousTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
        try {
            block()
        } finally {
            TimeZone.setDefault(previousTimeZone)
        }
    }

    private fun queryAssignmentLastTelemetryAt(assignmentId: Long): Instant =
        checkNotNull(
            TransactionManager.current().exec(
                stmt = "SELECT last_telemetry_at FROM vehicle_assignments WHERE id = ?",
                args = listOf(LongColumnType() to assignmentId),
                explicitStatementType = StatementType.SELECT,
            ) { rs ->
                if (rs.next()) rs.getObject(1, OffsetDateTime::class.java)?.toInstant() else null
            },
        )

    private fun queryExpiredPartitions(cutoff: Instant): List<Pair<String, Boolean>> =
        TransactionManager
            .current()
            .exec(
                stmt = "SELECT partition_name, detach_pending FROM list_expired_vehicle_locations_partitions(?)",
                args = listOf(InstantTimestamptzColumnType() to cutoff),
                explicitStatementType = StatementType.SELECT,
            ) { rs ->
                collectRows(rs) { row -> row.getString(1) to row.getBoolean(2) }
            }.orEmpty()

    private fun triggerPendingDetach(
        dataSource: DataSource,
        partitionName: String,
    ) {
        dataSource.connection.use { blocker ->
            startRepeatableReadBlocker(blocker)
            try {
                executeTimedOutConcurrentDetach(dataSource, partitionName)
            } finally {
                blocker.rollback()
                blocker.autoCommit = true
            }
        }
    }

    private fun startRepeatableReadBlocker(blocker: Connection) {
        blocker.autoCommit = false
        blocker.createStatement().use { stmt ->
            stmt.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
            stmt.executeQuery("SELECT COUNT(*) FROM vehicle_locations").use { rs -> assertTrue(rs.next()) }
        }
    }

    private fun executeTimedOutConcurrentDetach(
        dataSource: DataSource,
        partitionName: String,
    ) {
        dataSource.connection.use { connection ->
            val previousAutoCommit = connection.autoCommit
            connection.autoCommit = true
            val previousTimeout = readStatementTimeout(connection)
            try {
                executeDetachExpectingTimeout(connection, partitionName)
            } finally {
                restoreDetachConnection(connection, previousTimeout, previousAutoCommit)
            }
        }
    }

    private fun executeDetachExpectingTimeout(
        connection: Connection,
        partitionName: String,
    ) {
        val failure =
            assertFails {
                connection.createStatement().use { stmt ->
                    stmt.execute("SET statement_timeout = '150ms'")
                    stmt.execute("ALTER TABLE vehicle_locations DETACH PARTITION $partitionName CONCURRENTLY")
                }
            }
        assertSqlState(failure, "57014")
    }

    private fun readStatementTimeout(connection: Connection): String =
        connection.createStatement().use { stmt ->
            stmt.executeQuery("SHOW statement_timeout").use { rs ->
                check(rs.next()) { "SHOW statement_timeout returned no rows" }
                rs.getString(1)
            }
        }

    private fun restoreDetachConnection(
        connection: Connection,
        previousTimeout: String,
        previousAutoCommit: Boolean,
    ) {
        connection.prepareStatement("SELECT set_config('statement_timeout', ?, false)").use { stmt ->
            stmt.setString(1, previousTimeout)
            stmt.executeQuery().close()
        }
        if (!previousAutoCommit && !connection.isClosed) {
            connection.autoCommit = false
        }
    }

    private fun withMigratedDatabase(block: suspend (DataSource, Database, TransactionalRunner) -> Unit) {
        val postgres = PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
        postgres.start()
        try {
            val dataSource =
                DatabaseFactory.createHikariDataSource(
                    dbUrl = postgres.jdbcUrl,
                    dbUser = postgres.username,
                    dbPassword = postgres.password,
                    poolSize = 5,
                )
            try {
                runWithDataSource(dataSource, block)
            } finally {
                (dataSource as? AutoCloseable)?.close()
            }
        } finally {
            postgres.stop()
        }
    }

    private fun runWithDataSource(
        dataSource: DataSource,
        block: suspend (DataSource, Database, TransactionalRunner) -> Unit,
    ) {
        DatabaseFactory.runFlywayMigration(dataSource)
        val database = DatabaseFactory.createDatabase(dataSource)
        try {
            val tx = ExposedTransactionalRunner(database)
            runBlocking {
                insertUser(tx, email = "schema-test-1@example.com", name = "Schema Test One")
                insertUser(tx, email = "schema-test-2@example.com", name = "Schema Test Two")
                block(dataSource, database, tx)
            }
        } finally {
            TransactionManager.closeAndUnregister(database)
        }
    }

    private fun partitionNameFor(instant: Instant): String {
        val weekStart =
            instant
                .atOffset(ZoneOffset.UTC)
                .toLocalDate()
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return "vehicle_locations_p_${DateTimeFormatter.BASIC_ISO_DATE.format(weekStart)}"
    }

    private fun execStatement(sql: String) {
        TransactionManager.current().exec(sql)
    }

    private fun execSingleRow(
        sql: String,
        args: List<Pair<IColumnType<*>, Any?>>,
    ) {
        TransactionManager.current().exec(
            stmt = sql,
            args = args,
            explicitStatementType = StatementType.SELECT,
        ) { rs ->
            rs.next()
        }
    }

    private fun queryLong(
        sql: String,
        args: List<Pair<IColumnType<*>, Any?>> = emptyList(),
    ): Long =
        checkNotNull(
            TransactionManager.current().exec(
                stmt = sql,
                args = args,
                explicitStatementType = StatementType.SELECT,
            ) { rs ->
                if (rs.next()) rs.getLong(1) else null
            },
        )

    private fun queryStrings(
        sql: String,
        args: List<Pair<IColumnType<*>, Any?>> = emptyList(),
    ): List<String> =
        TransactionManager
            .current()
            .exec(
                stmt = sql,
                args = args,
                explicitStatementType = StatementType.SELECT,
            ) { rs ->
                collectRows(rs) { row -> row.getString(1) }
            }.orEmpty()

    private fun queryStringPairs(sql: String): List<Pair<String, String>> =
        TransactionManager
            .current()
            .exec(
                stmt = sql,
                explicitStatementType = StatementType.SELECT,
            ) { rs ->
                collectRows(rs) { row -> row.getString(1) to row.getString(2) }
            }.orEmpty()

    private fun <T> collectRows(
        rs: ResultSet,
        mapper: (ResultSet) -> T,
    ): List<T> {
        val rows = mutableListOf<T>()
        while (rs.next()) {
            rows += mapper(rs)
        }
        return rows
    }

    private fun assertSqlState(
        failure: Throwable,
        sqlState: String,
    ) {
        assertTrue(
            generateSequence<Throwable>(failure) { it.cause }
                .filterIsInstance<SQLException>()
                .any { it.sqlState == sqlState },
            "expected PostgreSQL SQLSTATE $sqlState but got $failure",
        )
    }
}
