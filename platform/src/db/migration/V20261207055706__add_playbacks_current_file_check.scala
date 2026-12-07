package db.migration

import java.nio.charset.StandardCharsets
import java.util.zip.CRC32

import org.flywaydb.core.api.migration.{BaseJavaMigration, Context}

/** A playback starts only on its video's current file: the newest confirmed one, not deleted. The
  * portal's insert names the file by its URL and leaves it to this trigger to say whether that file
  * still is the current one, so a file replaced between the command reading it and the commit fails
  * the insert here, by name. A URL that names no file at all fails here too: a BEFORE trigger runs
  * ahead of the constraints, so `file_id`'s NOT NULL is never what refuses it.
  *
  * ABORT, not FAIL: ABORT backs out the statement it stops, where FAIL keeps what the statement had
  * already written. rqlite then refuses the rest of the request, so nothing else the transaction
  * wrote lands either.
  *
  * A class rather than a script because the trigger's body holds a `;`: the rqlite driver cuts a
  * plain statement at every `;` outside quotes and comments, `BEGIN … END` included, and sends a
  * prepared one whole. The checksum is the statement's, so an edit to it is refused as an edit to a
  * script is.
  */
class V20261207055706__add_playbacks_current_file_check extends BaseJavaMigration:
  import V20261207055706__add_playbacks_current_file_check.Trigger

  override def migrate(context: Context): Unit =
    val statement = context.getConnection.prepareStatement(Trigger)
    try statement.execute()
    finally statement.close()

  override def getChecksum: Integer =
    val crc = CRC32()
    crc.update(Trigger.getBytes(StandardCharsets.UTF_8))
    Integer.valueOf(crc.getValue.toInt)
end V20261207055706__add_playbacks_current_file_check

object V20261207055706__add_playbacks_current_file_check:
  private val Trigger =
    """CREATE TRIGGER video_playbacks_on_current_file
      |BEFORE INSERT ON video_playbacks
      |WHEN NOT EXISTS (
      |    SELECT 1 FROM video_files f
      |    WHERE f.id = NEW.file_id
      |      AND f.deleted_at IS NULL
      |      AND f.confirmed_at = (
      |          SELECT MAX(c.confirmed_at) FROM video_files c
      |          WHERE c.video_id = f.video_id AND c.confirmed_at IS NOT NULL))
      |BEGIN
      |    SELECT RAISE(ABORT, 'video_playbacks: the file is not its video''s current one');
      |END""".stripMargin
