package es.brasatech.fastbite.config;

import es.brasatech.fastbite.application.mail.LocationLifecycleMailPort;
import es.brasatech.fastbite.application.platform.OwnerDeletionService;
import es.brasatech.fastbite.application.platform.PendingSandboxDeletionPort;
import es.brasatech.fastbite.application.platform.PendingSandboxExceptionSyncPort;
import es.brasatech.fastbite.application.platform.PendingSandboxOwnerDeletionPort;
import es.brasatech.fastbite.application.platform.PlatformAdminQueryPort;
import es.brasatech.fastbite.application.platform.SandboxLinkPort;
import es.brasatech.fastbite.controller.AdminConsoleSupport;
import es.brasatech.fastbite.controller.PlatformAdminController;
import es.brasatech.fastbite.domain.tenant.AdminAuditEntry;
import es.brasatech.fastbite.domain.tenant.JobRunRecord;
import es.brasatech.fastbite.domain.tenant.PendingOwnerDeletion;
import es.brasatech.fastbite.service.AdminQueueService;
import es.brasatech.fastbite.application.tenant.LocationLifecycleService;
import es.brasatech.fastbite.application.tenant.LocationNameHoldPort;
import es.brasatech.fastbite.application.tenant.NifTrialPort;
import es.brasatech.fastbite.application.tenant.SandboxArchiveStoragePort;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.SandboxPruningStore;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationGate;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationRequiredException;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationService;
import es.brasatech.fastbite.controller.EnvironmentAdvice;
import es.brasatech.fastbite.controller.OwnerWorkspaceController;
import es.brasatech.fastbite.controller.PlatformExceptionsController;
import es.brasatech.fastbite.controller.PlatformSandboxPruningController;
import es.brasatech.fastbite.controller.PlatformVerifactuAdminController;
import es.brasatech.fastbite.domain.I18nField;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;
import es.brasatech.fastbite.domain.tenant.SandboxPruningAction;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettings;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettingsAudit;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;
import es.brasatech.fastbite.domain.customization.CustomizationDto;
import es.brasatech.fastbite.domain.customization.CustomizationOptionDto;
import es.brasatech.fastbite.domain.group.Group;
import es.brasatech.fastbite.domain.order.CartItem;
import es.brasatech.fastbite.domain.order.Order;
import es.brasatech.fastbite.domain.order.OrderChannel;
import es.brasatech.fastbite.domain.order.OrderPaymentStatus;
import es.brasatech.fastbite.domain.payment.PaymentConfig;
import es.brasatech.fastbite.domain.product.ProductCustomizer;
import es.brasatech.fastbite.domain.product.ProductDto;
import es.brasatech.fastbite.domain.table.Table;
import es.brasatech.fastbite.domain.table.TableStatus;
import es.brasatech.fastbite.domain.user.Customer;
import es.brasatech.fastbite.domain.user.UserDto;
import es.brasatech.fastbite.domain.verifactu.VerifactuAuthorization;
import es.brasatech.fastbite.domain.verifactu.VerifactuAuthorizationStatus;
import es.brasatech.fastbite.dto.counter.CounterOrderRequest;
import es.brasatech.fastbite.dto.menu.*;
import es.brasatech.fastbite.dto.office.BackOfficeDto;
import es.brasatech.fastbite.dto.order.OrderCancelReason;
import es.brasatech.fastbite.dto.order.OrderStatusChange;
import org.springframework.aot.hint.*;

public class WebAdapterHints implements RuntimeHintsRegistrar {

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        hints.reflection().registerType(ThemeCatalog.Theme.class, MemberCategory.values());
        // #prices in the guest templates (PriceDialect): SpEL calls Prices.format reflectively
        hints.reflection().registerType(Prices.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(es.brasatech.fastbite.application.office.StaffAccountPort.Staff.class, MemberCategory.values());
        hints.resources().registerPattern("themes/**");
        hints.reflection().registerType(es.brasatech.fastbite.domain.tenant.SetupProgress.class, org.springframework.aot.hint.MemberCategory.values());
        // Read by the business details page and the VAT lines of guest carts
        hints.reflection().registerType(es.brasatech.fastbite.domain.fiscal.FiscalProfile.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.domain.fiscal.SpanishTaxId.Kind.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.domain.fiscal.VatBreakdown.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.domain.fiscal.VatBreakdown.Line.class, MemberCategory.values());
        // Tickets: read by the ticket templates, and stored as JSON lines by the JPA adapter
        for (Class<?> type : new Class<?>[]{es.brasatech.fastbite.domain.fiscal.FiscalTicket.class,
                es.brasatech.fastbite.domain.fiscal.FiscalTicket.Issuer.class,
                es.brasatech.fastbite.domain.fiscal.FiscalTicket.Correction.class,
                // The lists and the printed correction show why a customer was corrected
                es.brasatech.fastbite.domain.fiscal.CustomerCorrectionReason.class,
                es.brasatech.fastbite.domain.fiscal.CustomerCorrectionReason.Code.class,
                es.brasatech.fastbite.domain.fiscal.TicketLine.class,
                es.brasatech.fastbite.domain.fiscal.TicketLine.Option.class,
                es.brasatech.fastbite.domain.fiscal.TicketRecipient.class,
                // ticket.html prints a foreign customer's document type (idType().code())
                es.brasatech.fastbite.domain.fiscal.RecipientIdType.class,
                es.brasatech.fastbite.domain.fiscal.TicketKind.class,
                es.brasatech.fastbite.domain.fiscal.PaymentMethod.class,
                es.brasatech.fastbite.domain.allergen.Allergen.class,
                es.brasatech.fastbite.controller.AllergenChartController.Section.class,
                es.brasatech.fastbite.controller.AllergenChartController.OptionRow.class,
                es.brasatech.fastbite.controller.TicketController.SettleRequest.class,
                es.brasatech.fastbite.controller.TicketController.RefundRequest.class,
                es.brasatech.fastbite.controller.TicketController.CancelRequest.class,
                es.brasatech.fastbite.controller.TicketController.CorrectRecipientRequest.class,
                es.brasatech.fastbite.controller.EnvironmentAdvice.PlatformView.class,
                es.brasatech.fastbite.domain.fiscal.TicketCancellation.class,
                es.brasatech.fastbite.controller.BackOfficeController.ImageFolder.class,
                // Read by the legal pages
                es.brasatech.fastbite.controller.LegalController.Company.class,
                es.brasatech.fastbite.controller.LegalController.Plans.class,
                es.brasatech.fastbite.controller.LegalController.NavLink.class,
                // Read by the end-of-day report
                es.brasatech.fastbite.domain.fiscal.DayReport.class,
                es.brasatech.fastbite.domain.fiscal.DayReport.MethodTotal.class,
                es.brasatech.fastbite.domain.fiscal.DayReport.SeriesRange.class,
                es.brasatech.fastbite.domain.fiscal.DayReport.Cancelled.class,
                es.brasatech.fastbite.dto.counter.InvoiceDetails.class,
                es.brasatech.fastbite.domain.verifactu.VerifactuRecord.class,
                es.brasatech.fastbite.domain.verifactu.VerifactuRecord.Link.class,
                es.brasatech.fastbite.domain.verifactu.VerifactuRecord.Amendment.class,
                es.brasatech.fastbite.domain.verifactu.VerifactuRecord.Cancellation.class,
                es.brasatech.fastbite.domain.verifactu.VerifactuRecord.Submission.class,
                es.brasatech.fastbite.domain.verifactu.VerifactuStatus.class,
                es.brasatech.fastbite.application.verifactu.VerifactuService.Summary.class,
                es.brasatech.fastbite.application.verifactu.VerifactuSystem.class,
                es.brasatech.fastbite.application.verifactu.VerifactuDeclaration.class,
                es.brasatech.fastbite.application.verifactu.DeclarationArchive.SignedDeclaration.class,
                es.brasatech.fastbite.controller.InternalJobsController.JobRunSummary.class}) {
            hints.reflection().registerType(type, MemberCategory.values());
        }
        hints.reflection().registerType(es.brasatech.fastbite.application.tenant.OwnerWorkspaceService.Summary.class, org.springframework.aot.hint.MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.application.tenant.OwnerWorkspaceService.PracticeTable.class, org.springframework.aot.hint.MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.application.tenant.TenantBackupRestorePort.BackupPreview.class, org.springframework.aot.hint.MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.application.tenant.TenantBackupRestorePort.PromotionPreview.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.application.tenant.TenantBackupRestorePort.PromotionPreview.EntityDiff.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.application.tenant.TenantBackupRestorePort.PromotionPreview.ThemeDiff.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.application.tenant.TenantBackupRestorePort.PromotionPreview.ProductChange.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.application.platform.PromotionService.PromotionResult.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.application.platform.PromotionService.UndoResult.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.application.platform.PromotionService.UndoablePromotionInfo.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.controller.OwnerWorkspaceController.PromotionErrorResponse.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.controller.OwnerWorkspaceController.ConfirmPromotionRequest.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.application.tenant.TenantBackupRestorePort.DemoTemplateDescriptor.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.domain.tenant.BillingAccount.class, MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent.class, MemberCategory.values());
        // J52: Brasatech's own invoices, read by the owner billing page and the admin console
        for (Class<?> type : new Class<?>[]{es.brasatech.fastbite.domain.billing.BrasatechInvoice.class,
                es.brasatech.fastbite.domain.billing.BrasatechInvoice.Party.class,
                es.brasatech.fastbite.domain.billing.BrasatechInvoice.Correction.class,
                es.brasatech.fastbite.domain.billing.BrasatechVat.Amounts.class,
                es.brasatech.fastbite.application.billing.BrasatechInvoiceStore.Listed.class,
                es.brasatech.fastbite.application.billing.BrasatechInvoiceStore.Unmatched.class,
                es.brasatech.fastbite.application.billing.BrasatechInvoiceStore.RefundState.class,
                es.brasatech.fastbite.application.billing.BrasatechInvoiceDocuments.Document.class,
                es.brasatech.fastbite.application.billing.BrasatechInvoiceSettings.class}) {
            hints.reflection().registerType(type, MemberCategory.values());
        }
        hints.reflection().registerType(es.brasatech.fastbite.domain.tenant.SubscriptionPlan.class, MemberCategory.values());
        // Plans as data ("Planes"), read by the admin console and the owner billing page
        for (Class<?> type : new Class<?>[]{es.brasatech.fastbite.domain.tenant.PlanDefinition.class,
                es.brasatech.fastbite.domain.tenant.PlanPrice.class,
                es.brasatech.fastbite.domain.tenant.PlanFeature.class,
                es.brasatech.fastbite.domain.tenant.StripeMode.class,
                es.brasatech.fastbite.application.tenant.SubscriptionPlanService.AdminPlan.class,
                es.brasatech.fastbite.application.tenant.SubscriptionPlanService.PriceRow.class,
                es.brasatech.fastbite.application.tenant.SubscriptionPlanService.Offer.class,
                es.brasatech.fastbite.controller.PlanPriceText.PlanOption.class}) {
            hints.reflection().registerType(type, MemberCategory.values());
        }
        hints.reflection().registerType(es.brasatech.fastbite.domain.tenant.PlatformBillingSettings.class, MemberCategory.values());
        // Include directory entries too, so native resource discovery can traverse each location.
        hints.resources().registerPattern("db/migration/restaurant/**");
        hints.resources().registerPattern("db/migration/platform/**");
        hints.resources().registerPattern("static/**");
        hints.resources().registerPattern("templates/**");
        hints.resources().registerPattern("templates/mail/**");
        hints.resources().registerPattern("schema.sql");
        hints.resources().registerPattern("*_demo.zip");
        hints.resources().registerPattern("demo-templates.list");
        hints.reflection().registerType(TypeReference.of("es.brasatech.fastbite.jpa.tenant.DynamicDemoTemplateRegistry$TemplateManifest"), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of("es.brasatech.fastbite.jpa.tenant.DynamicDemoTemplateRegistry$TemplateManifest$LocalizedText"), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of("es.brasatech.fastbite.storage.CloudFileStorageService"), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of("es.brasatech.fastbite.storage.DiskFileStorageService"), MemberCategory.values());
        hints.resources().registerPattern("*.zip");
        hints.resources().registerResourceBundle("i18n/messages");
        // Spring reads each language's file as a plain resource: without them every page is in English
        hints.resources().registerPattern("i18n/messages*.properties");
        // The signed declaraciones responsables, one per version (scripts/sign-declaration.sh)
        hints.resources().registerPattern("declarations/*");

        // Serialization hints for session-stored objects
        hints.serialization().registerType(Boolean.class);
        hints.serialization().registerType(Integer.class);
        hints.serialization().registerType(Number.class);
        hints.serialization().registerType(byte[].class);
        hints.serialization().registerType(java.math.BigDecimal.class);
        hints.serialization().registerType(java.math.BigInteger.class);
        hints.serialization().registerType(java.util.ArrayList.class);
        hints.serialization().registerType(java.util.HashMap.class);
        hints.serialization().registerType(java.util.HashSet.class);
        hints.serialization().registerType(TypeReference.of("java.util.Collections$UnmodifiableSet"));
        hints.serialization().registerType(TypeReference.of("java.util.Collections$UnmodifiableRandomAccessList"));
        hints.serialization().registerType(TypeReference.of("java.util.Collections$UnmodifiableList"));
        hints.serialization().registerType(TypeReference.of(java.util.Collections.emptyList().getClass()));
        hints.serialization().registerType(CartItem.class);
        hints.serialization().registerType(ProductCustomizer.class);
        
        // Spring Security serialization
        hints.serialization().registerType(TypeReference.of("org.springframework.security.core.context.SecurityContextImpl"));
        hints.serialization().registerType(TypeReference.of("org.springframework.security.authentication.UsernamePasswordAuthenticationToken"));
        hints.serialization().registerType(TypeReference.of("org.springframework.security.core.userdetails.User"));
        hints.serialization().registerType(es.brasatech.fastbite.security.TenantUser.class);
        hints.serialization().registerType(TypeReference.of("org.springframework.security.core.authority.SimpleGrantedAuthority"));
        hints.serialization().registerType(TypeReference.of("org.springframework.security.core.authority.FactorGrantedAuthority"));
        // Everything else a signed-in session holds (see SessionSerializationHintsTest)
        for (String type : new String[]{
                "org.springframework.security.authentication.AbstractAuthenticationToken",
                "org.springframework.security.core.userdetails.User$AuthorityComparator",
                "org.springframework.security.web.authentication.WebAuthenticationDetails",
                "org.springframework.security.web.csrf.DefaultCsrfToken",
                "org.springframework.security.web.savedrequest.DefaultSavedRequest",
                "org.springframework.security.web.savedrequest.SavedCookie",
                "java.lang.String$CaseInsensitiveComparator",
                "java.time.Ser",
                "java.util.Collections$UnmodifiableCollection",
                "java.util.Locale",
                "java.util.TreeMap",
                "java.util.TreeSet",
                "java.lang.String",
                // Notices shown after a redirect (flash attributes)
                "org.springframework.web.servlet.FlashMap",
                "org.springframework.util.LinkedMultiValueMap",
                "org.springframework.util.MultiValueMapAdapter",
                "java.util.concurrent.CopyOnWriteArrayList",
                "java.util.LinkedHashMap"}) {
            hints.serialization().registerType(TypeReference.of(type));
        }
        hints.serialization().registerType(java.time.Instant.class);
        hints.serialization().registerType(es.brasatech.fastbite.domain.user.Role.class);
        hints.serialization().registerType(UserDto.class);
        hints.serialization().registerType(es.brasatech.fastbite.domain.fiscal.FiscalProfile.class);

        // Reflection hints for DTOs and Domain objects used in Thymeleaf/SpEL
        hints.reflection().registerType(TypeReference.of(java.math.BigDecimal.class), MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS, MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(TypeReference.of(java.math.BigInteger.class), MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS, MemberCategory.INVOKE_PUBLIC_METHODS);
        
        // Explicitly register Thymeleaf utility classes for SpEL
        hints.reflection().registerType(org.thymeleaf.expression.Lists.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(org.thymeleaf.expression.Numbers.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(org.thymeleaf.expression.Maps.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(org.thymeleaf.expression.Sets.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(org.thymeleaf.expression.Temporals.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(org.thymeleaf.expression.Strings.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(org.thymeleaf.expression.Messages.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        
        // Jackson 3 reflection support for native image
        hints.reflection().registerType(TypeReference.of("tools.jackson.databind.json.JsonMapper"), hint -> {
            hint.withMembers(MemberCategory.INVOKE_PUBLIC_METHODS);
            hint.withMethod("builder", java.util.Collections.emptyList(), ExecutableMode.INVOKE);
        });
        hints.reflection().registerType(TypeReference.of("tools.jackson.databind.ObjectMapper"), MemberCategory.INVOKE_PUBLIC_METHODS);

        hints.reflection().registerType(TypeReference.of(CounterOrderRequest.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(MenuData.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(Product.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(Customization.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(CustomizationType.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(CustomizationOption.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(CustomizationInputType.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(Tab.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(Cart.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(CartItem.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(BackOfficeDto.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(OrderCancelReason.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(OrderStatusChange.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(es.brasatech.fastbite.dto.order.DashboardOrder.class), MemberCategory.values());

        // Domain objects used in templates or JSON serialization
        hints.reflection().registerType(TypeReference.of(ProductCustomizer.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(Order.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(OrderChannel.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(OrderPaymentStatus.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(TableStatus.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(Customer.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(Table.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PaymentConfig.class), MemberCategory.values());

        hints.reflection().registerType(TypeReference.of(es.brasatech.fastbite.domain.order.ServiceType.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(es.brasatech.fastbite.domain.settings.RestaurantSettings.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(es.brasatech.fastbite.controller.TableQrController.TableQr.class), MemberCategory.values());

        // Translation editor
        hints.reflection().registerType(TypeReference.of(I18nField.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(es.brasatech.fastbite.domain.TranslatableText.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(es.brasatech.fastbite.domain.TranslatableType.class), MemberCategory.values());
        
        // Missing Domain DTOs
        hints.reflection().registerType(TypeReference.of(CustomizationDto.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(CustomizationOptionDto.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(Group.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(ProductDto.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of("es.brasatech.fastbite.jpa.tenant.TenantBackupRestoreAdapter$TenantBackupData"), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of("es.brasatech.fastbite.jpa.tenant.TenantBackupRestoreAdapter$OrderCounterBackup"), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of("es.brasatech.fastbite.jpa.settings.RestaurantSettingsEntity"), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of("es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeEntity"), MemberCategory.values());
        hints.reflection().registerType(es.brasatech.fastbite.domain.settings.GuestPrivacyNotice.class, MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(UserDto.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(es.brasatech.fastbite.domain.user.Role.class), MemberCategory.values());

        // Tenant Location reflection hints
        hints.reflection().registerType(TypeReference.of(es.brasatech.fastbite.domain.tenant.TenantLocation.class), MemberCategory.values());

        // Discount classes reflection hints
        hints.reflection().registerType(TypeReference.of(es.brasatech.fastbite.domain.discount.DiscountRule.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(es.brasatech.fastbite.domain.discount.DiscountScope.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(es.brasatech.fastbite.domain.discount.DiscountType.class), MemberCategory.values());

        // VERI*FACTU authorisation domain, opening step & reconciliation hints
        hints.reflection().registerType(TypeReference.of(VerifactuAuthorization.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(VerifactuAuthorizationStatus.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(VerifactuAuthorizationService.ReconcileSummary.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(VerifactuAuthorizationService.StartSigningResult.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(VerifactuAuthorizationService.StartSigningResult.Outcome.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(VerifactuAuthorizationService.RevokeResult.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(VerifactuAuthorizationService.RevokeResult.Outcome.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(OwnerWorkspaceController.VerifactuStepView.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(OwnerWorkspaceController.VerifactuStatusResponse.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(VerifactuAuthorizationGate.HoldReason.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(VerifactuAuthorizationRequiredException.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(EnvironmentAdvice.VerifactuBannerView.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformVerifactuAdminController.HeldLocationRow.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformVerifactuAdminController.NeedsRefundOrderRow.class), MemberCategory.values());

        // Location delete / close lifecycle hints
        hints.reflection().registerType(TypeReference.of(LocationLifecycleService.RemovalAction.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(LocationLifecycleService.DeleteResult.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(LocationLifecycleService.DeleteResult.Outcome.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(LocationLifecycleService.UndoResult.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(LocationLifecycleService.UndoResult.Outcome.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(LocationLifecycleService.CloseResult.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(LocationLifecycleService.CloseResult.Outcome.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(LocationLifecycleService.OnBehalfResult.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(LocationLifecycleService.OnBehalfResult.Outcome.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxLinkPort.ProductionLocationStatus.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PendingSandboxDeletionPort.PendingDeletion.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PendingSandboxDeletionPort.Action.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(LocationNameHoldPort.NameHold.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(NifTrialPort.NifTrial.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(LocationLifecycleMailPort.Action.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(LocationLifecycleMailPort.Scope.class), MemberCategory.values());

        // Platform admin exceptions hints
        hints.reflection().registerType(TypeReference.of(AdminException.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(AdminExceptionType.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(AdminExceptionTargetType.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformExceptionsController.LocationTargetRow.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformExceptionsController.ExceptionRow.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PendingSandboxExceptionSyncPort.PendingSync.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PendingSandboxExceptionSyncPort.Action.class), MemberCategory.values());

        // Sandbox pruning hints
        hints.reflection().registerType(TypeReference.of(SandboxPruningSettings.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxPruningSettingsAudit.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxPruningStage.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxPruningAction.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxPruningState.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxPruningService.RunSummary.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxPruningService.LocationView.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxPruningService.WakeResult.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxArchiveStoragePort.StoredArchive.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxPruningStore.EvaluationUpdate.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxPruningStore.RestoredArchiveCleanup.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformSandboxPruningController.LocationRow.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformSandboxPruningController.AuditRow.class), MemberCategory.values());

        // Unified admin console hints
        hints.reflection().registerType(TypeReference.of(AdminAuditEntry.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(JobRunRecord.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PendingOwnerDeletion.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PendingSandboxOwnerDeletionPort.Action.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PendingSandboxOwnerDeletionPort.PendingOwnerSync.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformAdminQueryPort.OwnerSummary.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformAdminQueryPort.LocationMetadata.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformAdminQueryPort.DirectoryLocationItem.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformAdminQueryPort.DirectoryOwnerItem.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformAdminQueryPort.PagedResult.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformAdminQueryPort.HomeCounts.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(SandboxLinkPort.SandboxLocationStatus.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(OwnerDeletionService.RequestResult.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(OwnerDeletionService.RequestResult.Outcome.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(OwnerDeletionService.UndoResult.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(OwnerDeletionService.UndoResult.Outcome.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(AdminQueueService.QueueStatus.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(AdminQueueService.RetryOutcome.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(AdminConsoleSupport.PageSlice.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformAdminController.OwnerRow.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformAdminController.DirectoryLocationRow.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformAdminController.JobRow.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformAdminController.AuditRow.class), MemberCategory.values());
        hints.reflection().registerType(TypeReference.of(PlatformAdminController.LinkStateView.class), MemberCategory.values());
    }
}
