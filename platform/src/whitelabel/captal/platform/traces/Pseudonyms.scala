package whitelabel.captal.platform.traces

import java.nio.charset.StandardCharsets.UTF_8
import javax.crypto.Mac as Hmac
import javax.crypto.spec.SecretKeySpec

import whitelabel.captal.core.annotations.Sensitivity
import whitelabel.captal.core.device.Mac

/** What a trace shows of a sensitive value: a pseudonym, the same for the same value under the same
  * key, so that one device or session can be followed from trace to trace without it showing.
  * HMAC-SHA256 under the key, not a plain hash: there are few enough MACs to hash them all and look
  * one up. A credential shows as [[Pseudonyms.Hidden]] whatever the key, and so does everything
  * when there is no key.
  */
final class Pseudonyms private (key: Option[SecretKeySpec]):

  def of(kind: Sensitivity, value: String): String =
    kind match
      case Sensitivity.Secret =>
        Pseudonyms.Hidden
      case _ =>
        key.fold(Pseudonyms.Hidden)(spec =>
          s"${Pseudonyms.prefix(kind)}#${digest(spec, normalized(kind, value))}")

  /** A value spelled two ways is one value: a MAC as UniFi writes it or with dashes, an email in
    * capitals.
    */
  private def normalized(kind: Sensitivity, value: String): String =
    kind match
      case Sensitivity.DeviceMac =>
        Mac.parse(value).fold(value)(_.show)
      case Sensitivity.Email =>
        value.trim.toLowerCase
      case _ =>
        value

  private def digest(spec: SecretKeySpec, value: String): String =
    val hmac = Hmac.getInstance(Pseudonyms.Algorithm)
    hmac.init(spec)
    hmac.doFinal(value.getBytes(UTF_8)).take(6).map(b => f"${b & 0xff}%02x").mkString
end Pseudonyms

object Pseudonyms:
  val Hidden = "***"

  private val Algorithm = "HmacSHA256"

  private def prefix(kind: Sensitivity): String =
    kind match
      case Sensitivity.Secret =>
        "secret"
      case Sensitivity.Email =>
        "email"
      case Sensitivity.DeviceMac =>
        "mac"
      case Sensitivity.Fingerprint =>
        "fingerprint"
      case Sensitivity.Session =>
        "session"

  def withKey(key: String): Pseudonyms = Pseudonyms(
    Some(SecretKeySpec(key.getBytes(UTF_8), Algorithm)))

  /** Every sensitive value hidden. */
  val withoutKey: Pseudonyms = Pseudonyms(None)

  /** Under `TRACE_PSEUDONYM_KEY`; [[withoutKey]] when it is unset. */
  lazy val fromEnvironment: Pseudonyms =
    sys.env.get("TRACE_PSEUDONYM_KEY").map(_.trim).filter(_.nonEmpty).fold(withoutKey)(withKey)
end Pseudonyms
