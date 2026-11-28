package net.midiandmore.jserv;

final class TrustXsbService implements P10Service {
    private final TrustService trusts;

    TrustXsbService(TrustService trusts) {
        this.trusts = trusts;
    }

    @Override
    public void onMessage(ServiceContext context, String sourceNumeric, String sourceNick, String message) {
        trusts.onXsbMessage(context, sourceNumeric, message);
    }
}
