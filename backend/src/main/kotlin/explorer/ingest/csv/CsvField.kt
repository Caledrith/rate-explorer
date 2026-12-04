package explorer.ingest.csv

/**
 * What a CSV column can be mapped to. The keys are the names the JSON rate file uses for the
 * same values, so both formats share one vocabulary.
 *
 * [aliases] are other headers people write for the field, already in the form
 * [ColumnGuesser.normalize] produces (lower case, letters and digits only). The key itself
 * always counts and is not repeated here.
 */
enum class CsvField(
    val key: String,
    val label: String,
    val required: Boolean = false,
    val aliases: List<String> = emptyList(),
) {
    BILLING_CODE(
        "billing_code",
        "Billing code",
        required = true,
        aliases = listOf("code", "cpt", "cptcode", "hcpcs", "hcpcscode", "cpthcpcs", "cpthcpcscode", "procedurecode", "proccode"),
    ),
    BILLING_CODE_TYPE(
        "billing_code_type",
        "Code type",
        required = true,
        aliases = listOf("codetype", "codesystem", "billingcodesystem"),
    ),
    NEGOTIATED_RATE(
        "negotiated_rate",
        "Negotiated rate",
        required = true,
        aliases = listOf("rate", "price", "amount", "negotiatedamount", "negotiatedprice", "allowedamount", "contractedrate"),
    ),
    TIN(
        "tin",
        "Tax ID",
        required = true,
        aliases = listOf("ein", "taxid", "taxidnumber", "tinvalue", "providertin", "providerein", "federaltaxid"),
    ),
    TIN_TYPE("tin_type", "Tax ID type", aliases = listOf("taxidtype")),
    NPI("npi", "NPI", aliases = listOf("providernpi", "npinumber", "nationalprovideridentifier")),
    BUSINESS_NAME(
        "business_name",
        "Provider name",
        aliases = listOf("providername", "provider", "organizationname", "orgname", "practicename", "groupname"),
    ),
    BILLING_CLASS("billing_class", "Billing class", aliases = listOf("class")),
    NEGOTIATED_TYPE("negotiated_type", "Negotiated type", aliases = listOf("ratetype")),
    SETTING("setting", "Setting"),
    SERVICE_CODE(
        "service_code",
        "Place of service",
        aliases = listOf("placeofservice", "placeofservicecode", "pos", "poscode"),
    ),
    BILLING_CODE_MODIFIER("billing_code_modifier", "Modifiers", aliases = listOf("modifier", "modifiers", "mod")),
    EXPIRATION_DATE("expiration_date", "Expiration date", aliases = listOf("expiration", "expires", "expirydate", "enddate")),
    NAME("name", "Code name", aliases = listOf("codename", "servicename", "procedurename", "shortdescription")),
    DESCRIPTION("description", "Code description", aliases = listOf("codedescription", "desc", "longdescription", "proceduredescription")),
    BILLING_CODE_TYPE_VERSION("billing_code_type_version", "Code type version", aliases = listOf("codetypeversion")),
    NEGOTIATION_ARRANGEMENT("negotiation_arrangement", "Negotiation arrangement", aliases = listOf("arrangement")),
    ADDITIONAL_INFORMATION("additional_information", "Additional information", aliases = listOf("notes", "note", "comment", "comments")),
    ;

    companion object {
        private val byKey = entries.associateBy { it.key }

        fun fromKey(key: String): CsvField? = byKey[key]

        val requiredFields: List<CsvField> = entries.filter { it.required }
    }
}
