package whitelabel.captal.core.annotations

import scala.annotation.StaticAnnotation

/** A value no trace shows as it is: a guest's, or a credential. On a field it marks that field; on
  * a type's schema, every value of the type. What it shows instead is the reader's to decide — a
  * trace shows a pseudonym — so the kind says what the value is, not how to hide it.
  *
  * An annotation rather than a type of its own, so that a field of a type that is not sensitive
  * everywhere — a `Mac`, which is an access point's too — can still be marked where it is a
  * guest's.
  */
final case class sensitive(kind: Sensitivity) extends StaticAnnotation

/** What a [[sensitive]] value is. */
enum Sensitivity:
  /** A credential: a controller's token. */
  case Secret

  /** A guest's email. */
  case Email

  /** The MAC of a guest's device. An access point's is not a guest's. */
  case DeviceMac

  /** The fingerprint the link shortener computes for a guest's device. */
  case Fingerprint

  /** A session's id, which its cookie carries: whoever has it is that guest to the portal. */
  case Session
