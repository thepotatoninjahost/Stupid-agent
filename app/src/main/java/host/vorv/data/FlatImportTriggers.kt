package host.vorv.data

/**
 * The triggers that keep the flat-memory import queue honest.
 *
 * The queue is a table; a trigger is what writes to it. Every way a flat row
 * can change — a new row, an edited row, an explicit forget, a delete — is
 * caught here, so the truth layer never keeps a fact the flat memory has
 * retired, and never misses a fact the flat memory has stored.
 *
 * The same SQL runs in two places: the v10 → v11 migration, for databases
 * that are upgraded, and the bridge itself, for a database created fresh
 * (Room writes the tables, not the triggers).
 */
object FlatImportTriggers {

    const val INSERT = """
        CREATE TRIGGER IF NOT EXISTS `knowledge_flat_import_insert`
        AFTER INSERT ON `knowledge`
        BEGIN
          INSERT OR REPLACE INTO `flat_memory_imports` (`rowId`, `ts`, `state`, `updatedAt`)
          VALUES (NEW.`id`, NEW.`ts`, 0, NEW.`ts`);
          UPDATE `flat_memory_imports`
          SET `state` = CASE WHEN `state` = 1 THEN 2 ELSE `state` END,
              `updatedAt` = NEW.`ts`
          WHERE `rowId` = NEW.`supersedesId`;
        END
    """

    /**
     * An edited row has to be imported again: the statement it makes now can
     * differ from the one it made before. A row that is only *recalled* (its
     * counters move) is not an edit, and must not re-enter the queue.
     */
    const val UPDATE = """
        CREATE TRIGGER IF NOT EXISTS `knowledge_flat_import_update`
        AFTER UPDATE ON `knowledge`
        WHEN NEW.`content` != OLD.`content`
          OR NEW.`ts` != OLD.`ts`
          OR NEW.`source` != OLD.`source`
          OR NEW.`confidence` != OLD.`confidence`
          OR NEW.`citationType` != OLD.`citationType`
        BEGIN
          INSERT OR REPLACE INTO `flat_memory_imports` (`rowId`, `ts`, `state`, `updatedAt`)
          VALUES (NEW.`id`, NEW.`ts`, 0, NEW.`ts`);
        END
    """

    /** An explicit forget retires the row: its evidence has to go. */
    const val FORGET = """
        CREATE TRIGGER IF NOT EXISTS `knowledge_flat_import_forget`
        AFTER UPDATE ON `knowledge`
        WHEN NEW.`forgottenAt` IS NOT NULL AND OLD.`forgottenAt` IS NULL
        BEGIN
          UPDATE `flat_memory_imports`
          SET `state` = CASE WHEN `state` = 1 THEN 2 ELSE `state` END,
              `updatedAt` = NEW.`forgottenAt`
          WHERE `rowId` = NEW.`id`;
        END
    """

    /** A deleted row is retired for the same reason a forgotten one is. */
    const val DELETE = """
        CREATE TRIGGER IF NOT EXISTS `knowledge_flat_import_delete`
        AFTER DELETE ON `knowledge`
        BEGIN
          UPDATE `flat_memory_imports`
          SET `state` = CASE WHEN `state` = 1 THEN 2 ELSE `state` END
          WHERE `rowId` = OLD.`id`;
        END
    """

    /** The trigger whose presence says the queue is being maintained. */
    const val MARKER = "knowledge_flat_import_insert"

    val ALL = listOf(INSERT, UPDATE, FORGET, DELETE)
}
