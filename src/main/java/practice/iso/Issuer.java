package practice.iso;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/** The decision logic behind an issuer host: in memory (AuthEngine) or database backed (DbIssuer). */
interface Issuer {

    /** Returns null for an MTI this issuer does not support; the host then sends nothing back. */
    AuthEngine.Outcome handle(ISOMsg req) throws ISOException;

    AuthEngine.Outcome reject(ISOMsg req, String code, String reason) throws ISOException;
}
