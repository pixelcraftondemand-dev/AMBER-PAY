package sl.anbarrpay.coreapi.checkout;

import java.util.Optional;
import org.springframework.stereotype.Component;
import sl.anbarrpay.coreapi.auth.AuthUserStore;
import sl.anbarrpay.coreapi.ledger.LedgerWalletService;

/**
 * Resolves a merchant's payout wallet. Bootstrap tier: the merchant identity
 * is the configured API key id, and its wallet belongs to the merchant user
 * registered as {@code <keyId>@merchant.anbarrpay.sl}. Replaced by the real
 * app.merchants binding when merchant onboarding lands.
 */
@Component
public class MerchantWallets {

    private final AuthUserStore users;
    private final LedgerWalletService ledger;

    public MerchantWallets(AuthUserStore users, LedgerWalletService ledger) {
        this.users = users;
        this.ledger = ledger;
    }

    public Optional<String> walletFor(String merchantKeyId) {
        return users.findByEmail(merchantKeyId + "@merchant.anbarrpay.sl")
            .flatMap(user -> ledger.findWalletForUser(user.id()))
            .map(LedgerWalletService.WalletRecord::id);
    }
}
