package works.weave.socks.orders.config;

import org.junit.Test;

public class UnitApiTokens {

    @Test(expected = ApiTokens.ForbiddenException.class)
    public void adminDisabledWithoutToken() {
        new ApiTokens("", "x").requireAdmin("anything");
    }

    @Test(expected = ApiTokens.ForbiddenException.class)
    public void adminWrongToken() {
        new ApiTokens("secret", "x").requireAdmin(null, "nope");
    }

    @Test
    public void adminAcceptsEitherHeader() {
        ApiTokens tokens = new ApiTokens("secret", "x");
        tokens.requireAdmin("secret", null);
        tokens.requireAdmin(null, "secret");
    }

    @Test(expected = ApiTokens.NotConfiguredException.class)
    public void internalFailsClosedWithoutToken() {
        new ApiTokens("a", null).requireInternal("anything");
    }

    @Test(expected = ApiTokens.ForbiddenException.class)
    public void internalWrongToken() {
        new ApiTokens("a", "internal").requireInternal("internal2");
    }

    @Test
    public void internalRightToken() {
        new ApiTokens("a", "internal").requireInternal("internal");
    }
}
