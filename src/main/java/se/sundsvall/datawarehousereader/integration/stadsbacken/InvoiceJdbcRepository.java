package se.sundsvall.datawarehousereader.integration.stadsbacken;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import se.sundsvall.datawarehousereader.api.model.invoice.CustomerInvoice;
import se.sundsvall.datawarehousereader.api.model.invoice.CustomerInvoiceResponse;
import se.sundsvall.dept44.models.api.paging.PagingAndSortingMetaData;

import static java.lang.Boolean.TRUE;
import static java.util.Optional.ofNullable;
import static java.util.function.Predicate.not;
import static org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static se.sundsvall.datawarehousereader.Constants.UNKNOWN_CUSTOMER_TYPE;
import static se.sundsvall.datawarehousereader.api.model.CustomerType.fromValue;

// The sortable column names (periodFrom, periodTo, ...) coincidentally match some bind-parameter name constants
// (PERIOD_FROM, PERIOD_TO) but are a different concept - SQL column names - so they are kept as literals like every other
// column name, rather than reusing the parameter constants. Suppresses the resulting duplicate-literal warnings
// (SonarLint java:S1192 / IntelliJ DuplicateStringLiteralInspection).
@SuppressWarnings({
	"java:S1192", "DuplicateStringLiteralInspection"
})
@Repository
@CircuitBreaker(name = "invoiceJdbcRepository")
public class InvoiceJdbcRepository {

	private static final String FUNCTION_PAGE_NUMBER = "functionPageNumber";
	private static final String FUNCTION_PAGE_SIZE = "functionPageSize";
	private static final String ORGANIZATION_IDS = "organizationIds";
	private static final String CUSTOMER_IDS = "customerIds";
	private static final String PERIOD_FROM = "periodFrom";
	private static final String PERIOD_TO = "periodTo";
	private static final String SORT_BY = "sortBy";
	private static final String FACILITY_IDS = "facilityIds";
	private static final String INVOICE_STATUS = "invoiceStatus";
	private static final String INVOICE_NUMBERS = "invoiceNumbers";
	private static final String OFFSET = "offset";
	private static final String FETCH = "fetch";

	/**
	 * The function pages internally, but status and facility filtering must be applied to the full result set after the
	 * function has run. The function is therefore called for "all" rows (page one, very large page size) and the actual
	 * filtering, sorting and paging is performed by the wrapping query below.
	 */
	private static final int FUNCTION_PAGE_SIZE_VALUE = 1_000_000;

	private static final String DEFAULT_SORT_COLUMN = "periodFrom";

	/**
	 * Whitelist mapping a (lower cased) requested sortBy value to the actual column name used both as function argument and
	 * in the wrapping ORDER BY clause. Anything not present here (including null/blank) falls back to
	 * {@link #DEFAULT_SORT_COLUMN},
	 * which also guards the ORDER BY against SQL injection since the column name is concatenated into the statement.
	 */
	private static final Map<String, String> ALLOWED_SORT_COLUMNS = Map.of(
		"periodfrom", "periodFrom",
		"periodto", "periodTo",
		"invoicedate", "InvoiceDate",
		"duedate", "DueDate",
		"invoicenumber", "InvoiceNumber",
		"totalamount", "TotalAmount");

	private static final String ORDER_BY_PLACEHOLDER = "{orderByColumns}";
	private static final String INVOICE_COLUMNS_PLACEHOLDER = "{invoiceColumns}";
	private static final String INVOICE_ROW_RANKS_PLACEHOLDER = "{invoiceRowRanks}";
	private static final String ROW_FILTERS_PLACEHOLDER = "{rowFilters}";
	private static final String INVOICE_FILTERS_PLACEHOLDER = "{invoiceFilters}";

	/** Stable tie breaker so paging is deterministic when the primary sort column has duplicate values. */
	private static final String TIE_BREAKER_COLUMN = "inner_query.InvoiceNumber";

	/**
	 * Folds the rows of one invoice into one row. Distinct facility ids and descriptions are joined by ", ",
	 * the period runs from the earliest periodFrom to the latest periodTo, and MAX picks the remaining columns,
	 * which are the same on every row. Expects the rows as invoice_rows, ranked by {@link #INVOICE_ROW_RANKS}.
	 */
	private static final String INVOICE_COLUMNS = """
		MAX(invoice_rows.CustomerId) AS CustomerId,
		MAX(invoice_rows.CustomerType) AS CustomerType,
		STRING_AGG(CASE WHEN invoice_rows.facility_rank = 1 THEN invoice_rows.FacilityId END, ', ')
		    WITHIN GROUP (ORDER BY invoice_rows.InvoiceDescription, invoice_rows.FacilityId) AS FacilityId,
		STRING_AGG(CASE WHEN invoice_rows.description_rank = 1 THEN invoice_rows.InvoiceDescription END, ', ')
		    WITHIN GROUP (ORDER BY invoice_rows.InvoiceDescription, invoice_rows.FacilityId) AS InvoiceDescription,
		MAX(invoice_rows.InvoiceDate) AS InvoiceDate,
		MAX(invoice_rows.InvoiceName) AS InvoiceName,
		MAX(invoice_rows.InvoiceType) AS InvoiceType,
		MAX(invoice_rows.InvoiceStatus) AS InvoiceStatus,
		MAX(invoice_rows.OcrNumber) AS OcrNumber,
		MAX(invoice_rows.DueDate) AS DueDate,
		MIN(invoice_rows.periodFrom) AS periodFrom,
		MAX(invoice_rows.periodTo) AS periodTo,
		MAX(invoice_rows.TotalAmount) AS TotalAmount,
		MAX(invoice_rows.AmountVatIncluded) AS AmountVatIncluded,
		MAX(invoice_rows.AmountVatExcluded) AS AmountVatExcluded,
		MAX(invoice_rows.VatEligiblaAmount) AS VatEligiblaAmount,
		MAX(invoice_rows.Rounding) AS Rounding,
		MAX(invoice_rows.OrganizationGroup) AS OrganizationGroup,
		MAX(invoice_rows.OrganizationId) AS OrganizationId,
		MAX(invoice_rows.Administration) AS Administration,
		MAX(invoice_rows.Street) AS Street,
		MAX(invoice_rows.PostalCode) AS PostalCode,
		MAX(invoice_rows.City) AS City,
		MAX(invoice_rows.CareOf) AS CareOf,
		MAX(invoice_rows.InvoiceReference) AS InvoiceReference,
		TRY_CAST(MAX(CAST(invoice_rows.pdfAvailable AS varchar(5))) AS bit) AS pdfAvailable""";

	/** Ranks the rows of an invoice, so that every distinct facility id and description is aggregated once. */
	private static final String INVOICE_ROW_RANKS = """
		ROW_NUMBER() OVER (PARTITION BY invoice_row.InvoiceNumber, invoice_row.FacilityId ORDER BY (SELECT NULL)) AS facility_rank,
		ROW_NUMBER() OVER (PARTITION BY invoice_row.InvoiceNumber, invoice_row.InvoiceDescription ORDER BY (SELECT NULL)) AS description_rank""";

	/**
	 * Reads one row per invoice and facility/service from fnInvoiceWithPagingAndSort and folds them into one row
	 * per invoice with {@link #INVOICE_COLUMNS}. The outer query then filters, orders and pages the invoices.
	 * This is used instead of fnInvoiceNumberWithPagingAndSort, which returns the invoices already folded but
	 * reads the same data several times over and is therefore several times slower.
	 */
	private static final String SQL_TEMPLATE = """
		SELECT inner_query.*, COUNT(*) OVER () AS FilteredTotalRecords
		FROM (
		    SELECT invoice_rows.InvoiceNumber,
		           MAX(invoice_rows.InvoiceID) AS InvoiceID,
		           MAX(invoice_rows.JointInvoiceid) AS JointInvoiceid,
		           {invoiceColumns}
		    FROM (
		        SELECT invoice_row.*,
		               {invoiceRowRanks}
		        FROM [kundinfo].[fnInvoiceWithPagingAndSort] ( :functionPageNumber, :functionPageSize, :organizationIds, :customerIds, :periodFrom, :periodTo, :sortBy ) AS invoice_row
		    ) AS invoice_rows
		    GROUP BY invoice_rows.InvoiceNumber
		) AS inner_query
		WHERE (:invoiceStatus IS NULL OR inner_query.InvoiceStatus = :invoiceStatus)
		  AND (:invoiceNumbers IS NULL OR inner_query.InvoiceNumber IN (
		        SELECT CAST(value AS bigint) FROM STRING_SPLIT(:invoiceNumbers, ',')))
		  AND (:facilityIds IS NULL OR EXISTS (
		        SELECT 1 FROM STRING_SPLIT(:facilityIds, ',') facility
		        WHERE inner_query.FacilityId LIKE '%' + LTRIM(RTRIM(facility.value)) + '%'))
		ORDER BY {orderByColumns}
		OFFSET :offset ROWS FETCH NEXT :fetch ROWS ONLY"""
		.replace(INVOICE_COLUMNS_PLACEHOLDER, INVOICE_COLUMNS)
		.replace(INVOICE_ROW_RANKS_PLACEHOLDER, INVOICE_ROW_RANKS);

	/**
	 * Reads the requested invoice numbers from vInvoice_Test_251126 and folds them with {@link #INVOICE_COLUMNS}.
	 * The view lacks the invoice id, which is read from fnInvoiceDetails, and the joint invoice id, which is left
	 * empty. Rows without a period are left out, as the functions leave them out. The optional filters are added
	 * by {@link #buildViewSql(CustomerInvoiceQuery, String)}.
	 */
	private static final String VIEW_SQL_TEMPLATE = """
		SELECT inner_query.*,
		       (SELECT MAX(details.invoiceid)
		          FROM [kundinfo].[fnInvoiceDetails] ( inner_query.InvoiceNumber, NULL ) AS details) AS InvoiceID,
		       CAST(NULL AS bigint) AS JointInvoiceid,
		       COUNT(*) OVER () AS FilteredTotalRecords
		FROM (
		    SELECT CAST(invoice_rows.InvoiceNumber AS bigint) AS InvoiceNumber,
		           {invoiceColumns}
		    FROM (
		        SELECT invoice_row.*,
		               {invoiceRowRanks}
		        FROM [kundinfo].[vInvoice_Test_251126] AS invoice_row
		        WHERE invoice_row.CustomerId IN (SELECT CAST(LTRIM(RTRIM(value)) AS varchar(50)) FROM STRING_SPLIT(:customerIds, ','))
		          AND invoice_row.InvoiceNumber IN (SELECT CAST(LTRIM(RTRIM(value)) AS varchar(50)) FROM STRING_SPLIT(:invoiceNumbers, ','))
		          AND invoice_row.periodFrom IS NOT NULL
		          AND invoice_row.periodTo IS NOT NULL
		          {rowFilters}
		    ) AS invoice_rows
		    GROUP BY invoice_rows.InvoiceNumber
		) AS inner_query
		{invoiceFilters}
		ORDER BY {orderByColumns}
		OFFSET :offset ROWS FETCH NEXT :fetch ROWS ONLY"""
		.replace(INVOICE_COLUMNS_PLACEHOLDER, INVOICE_COLUMNS)
		.replace(INVOICE_ROW_RANKS_PLACEHOLDER, INVOICE_ROW_RANKS);

	// Optional filters for VIEW_SQL_TEMPLATE. Row filters narrow the view down before aggregation, as the functions filter
	// organization and period per row. Invoice filters apply to the aggregated invoice, as SQL_TEMPLATE does.
	private static final String VIEW_ORGANIZATION_FILTER = "AND invoice_row.OrganizationId IN (SELECT CAST(LTRIM(RTRIM(value)) AS varchar(20)) FROM STRING_SPLIT(:organizationIds, ','))";
	private static final String VIEW_PERIOD_FROM_FILTER = "AND invoice_row.periodFrom >= :periodFrom";
	private static final String VIEW_PERIOD_TO_FILTER = "AND invoice_row.periodTo <= :periodTo";
	private static final String VIEW_STATUS_FILTER = "inner_query.InvoiceStatus = :invoiceStatus";
	private static final String VIEW_FACILITY_FILTER = """
		EXISTS (SELECT 1 FROM STRING_SPLIT(:facilityIds, ',') facility
		        WHERE inner_query.FacilityId LIKE '%' + LTRIM(RTRIM(facility.value)) + '%')""";

	private final NamedParameterJdbcTemplate jdbcTemplate;

	public InvoiceJdbcRepository(final NamedParameterJdbcTemplate jdbcTemplate) {
		this.jdbcTemplate = jdbcTemplate;
	}

	public CustomerInvoiceResponse getInvoices(final CustomerInvoiceQuery query) {
		final var sortColumns = resolveSortColumns(query.getSortBy());
		final var sortDirection = resolveSortDirection(query.getSortDirection());

		final var parameters = new MapSqlParameterSource()
			.addValue(FUNCTION_PAGE_NUMBER, 1)
			.addValue(FUNCTION_PAGE_SIZE, FUNCTION_PAGE_SIZE_VALUE)
			.addValue(ORGANIZATION_IDS, query.getOrganizationIds())
			.addValue(CUSTOMER_IDS, query.getCustomerIds())
			.addValue(PERIOD_FROM, query.getPeriodFrom())
			.addValue(PERIOD_TO, query.getPeriodTo())
			.addValue(SORT_BY, sortColumns.getFirst())  // resolveSortColumns always returns at least DEFAULT_SORT_COLUMN, i.e. no null here
			.addValue(FACILITY_IDS, query.getFacilityIds())
			.addValue(INVOICE_STATUS, query.getStatus())
			.addValue(INVOICE_NUMBERS, query.getInvoiceNumbers())
			.addValue(OFFSET, (query.getPage() - 1) * query.getLimit())
			.addValue(FETCH, query.getLimit());

		final var sql = SQL_TEMPLATE.replace(ORDER_BY_PLACEHOLDER, buildOrderByColumns(sortColumns, sortDirection));

		return jdbcTemplate.query(sql, parameters, createExtractor(query, sortColumns, sortDirection));
	}

	/**
	 * Looks the requested invoices up in the invoice view, which can be narrowed down to the invoice numbers
	 * before anything is read. The view lacks the invoice history and keeps invoices without a pdf, so its answer
	 * is only used when every requested invoice was found and has a pdf. Otherwise empty is returned, and the
	 * invoices are read with {@link #getInvoices(CustomerInvoiceQuery)}.
	 */
	public Optional<CustomerInvoiceResponse> findInvoicesInView(final CustomerInvoiceQuery query) {
		if (query.getCustomerIds() == null || query.getInvoiceNumbers() == null) {
			return Optional.empty();
		}

		final var sortColumns = resolveSortColumns(query.getSortBy());
		final var sortDirection = resolveSortDirection(query.getSortDirection());

		final var parameters = new MapSqlParameterSource()
			.addValue(CUSTOMER_IDS, query.getCustomerIds())
			.addValue(INVOICE_NUMBERS, query.getInvoiceNumbers())
			.addValue(ORGANIZATION_IDS, query.getOrganizationIds())
			.addValue(PERIOD_FROM, query.getPeriodFrom())
			.addValue(PERIOD_TO, query.getPeriodTo())
			.addValue(INVOICE_STATUS, query.getStatus())
			.addValue(FACILITY_IDS, query.getFacilityIds())
			.addValue(OFFSET, (query.getPage() - 1) * query.getLimit())
			.addValue(FETCH, query.getLimit());

		final var sql = buildViewSql(query, buildOrderByColumns(sortColumns, sortDirection));

		return ofNullable(jdbcTemplate.query(sql, parameters, createExtractor(query, sortColumns, sortDirection)))
			.filter(response -> containsAllWithPdf(response, query.getInvoiceNumbers()));
	}

	/**
	 * Adds only the filters actually supplied. Catch-all "IS NULL OR" predicates are avoided on purpose: the plan
	 * cached for a statement is reused whatever the parameters, and with such predicates SQL Server reads every
	 * invoice of the customer even when an invoice number is given.
	 */
	private static String buildViewSql(final CustomerInvoiceQuery query, final String orderByColumns) {
		final var rowFilters = new ArrayList<String>();
		if (query.getOrganizationIds() != null) {
			rowFilters.add(VIEW_ORGANIZATION_FILTER);
		}
		if (query.getPeriodFrom() != null) {
			rowFilters.add(VIEW_PERIOD_FROM_FILTER);
		}
		if (query.getPeriodTo() != null) {
			rowFilters.add(VIEW_PERIOD_TO_FILTER);
		}

		final var invoiceFilters = new ArrayList<String>();
		if (query.getStatus() != null) {
			invoiceFilters.add(VIEW_STATUS_FILTER);
		}
		if (query.getFacilityIds() != null) {
			invoiceFilters.add(VIEW_FACILITY_FILTER);
		}

		return VIEW_SQL_TEMPLATE
			.replace(ROW_FILTERS_PLACEHOLDER, String.join(" ", rowFilters))
			.replace(INVOICE_FILTERS_PLACEHOLDER, invoiceFilters.isEmpty() ? "" : "WHERE " + String.join(" AND ", invoiceFilters))
			.replace(ORDER_BY_PLACEHOLDER, orderByColumns);
	}

	/**
	 * The view's answer is complete only when every requested invoice is on the returned page, and the function is only
	 * known to include an invoice the view returns when that invoice has a pdf.
	 */
	private static boolean containsAllWithPdf(final CustomerInvoiceResponse response, final String invoiceNumbers) {
		final var requested = Arrays.stream(invoiceNumbers.split(","))
			.map(String::trim)
			.filter(not(String::isBlank))
			.distinct()
			.count();
		final var invoices = ofNullable(response.getInvoices()).orElseGet(List::of);

		return invoices.size() == requested
			&& invoices.stream().allMatch(invoice -> TRUE.equals(invoice.getPdfAvailable()));
	}

	/** The sort order is only echoed back in the metadata when the caller asked for one. */
	private static CustomerInvoiceResponseExtractor createExtractor(final CustomerInvoiceQuery query, final List<String> sortColumns, final Sort.Direction sortDirection) {
		final var metadataSortBy = isSupplied(query.getSortBy()) ? sortColumns : null;
		final var metadataSortDirection = metadataSortBy != null ? sortDirection : null;
		return new CustomerInvoiceResponseExtractor(query.getPage(), query.getLimit(), metadataSortBy, metadataSortDirection);
	}

	/**
	 * Applies the requested direction to every primary sort column, then appends the {@link #TIE_BREAKER_COLUMN} so paging
	 * stays deterministic when the primary columns have duplicate values. The tie breaker is always kept ascending (its
	 * direction is irrelevant) and is omitted when it is already one of the requested columns, since a column may appear
	 * only once in an ORDER BY. {@code direction.name()} yields the literal {@code ASC} or {@code DESC} and every column
	 * comes from the whitelist, so concatenating them into the statement is injection safe.
	 */
	private static String buildOrderByColumns(final List<String> sortColumns, final Sort.Direction direction) {
		final var clauses = new ArrayList<String>();
		sortColumns.forEach(column -> clauses.add("inner_query." + column + " " + direction.name()));
		if (sortColumns.stream().noneMatch(column -> ("inner_query." + column).equals(TIE_BREAKER_COLUMN))) {
			clauses.add(TIE_BREAKER_COLUMN);
		}
		return String.join(", ", clauses);
	}

	/**
	 * Maps each requested sort value to its whitelisted column, dropping anything not in the whitelist (which also guards
	 * the ORDER BY against SQL injection). Falls back to {@link #DEFAULT_SORT_COLUMN} when nothing valid remains, so the
	 * result is always non-empty.
	 */
	static List<String> resolveSortColumns(final List<String> sortBy) {
		final var resolved = ofNullable(sortBy).orElseGet(List::of).stream()
			.filter(Objects::nonNull)
			.map(value -> value.trim().toLowerCase(Locale.ROOT))
			.map(ALLOWED_SORT_COLUMNS::get)
			.filter(Objects::nonNull)
			.toList();

		if (resolved.isEmpty()) {
			return List.of(DEFAULT_SORT_COLUMN);
		}
		return resolved;
	}

	/** A null direction (nothing requested) defaults to ascending, mirroring SQL's own default. */
	static Sort.Direction resolveSortDirection(final Sort.Direction sortDirection) {
		return ofNullable(sortDirection).orElse(Sort.DEFAULT_DIRECTION);
	}

	private static boolean isSupplied(final List<String> sortBy) {
		return sortBy != null && sortBy.stream().anyMatch(value -> value != null && !value.isBlank());
	}

	static class CustomerInvoiceResponseExtractor implements ResultSetExtractor<CustomerInvoiceResponse> {

		private final int pageNumber;
		private final int pageSize;
		private final List<String> sortBy;
		private final Sort.Direction sortDirection;

		CustomerInvoiceResponseExtractor(final int pageNumber, final int pageSize, final List<String> sortBy, final Sort.Direction sortDirection) {
			this.pageNumber = pageNumber;
			this.pageSize = pageSize;
			this.sortBy = sortBy;
			this.sortDirection = sortDirection;
		}

		@Override
		public CustomerInvoiceResponse extractData(final ResultSet rs) throws SQLException, DataAccessException {
			final List<CustomerInvoice> items = new ArrayList<>();
			var totalRecords = 0;

			while (rs.next()) {
				items.add(mapRow(rs));
				if (items.size() == 1) {
					totalRecords = rs.getInt("FilteredTotalRecords");
				}
			}

			final var totalPages = pageSize == 0 ? 0 : (int) Math.ceil((double) totalRecords / pageSize);

			final var metaData = PagingAndSortingMetaData.create()
				.withPage(pageNumber)
				.withLimit(pageSize)
				.withCount(items.size())
				.withTotalRecords(totalRecords)
				.withTotalPages(totalPages)
				.withSortBy(sortBy)
				.withSortDirection(sortDirection);

			return CustomerInvoiceResponse.create()
				.withMetaData(metaData)
				.withInvoices(items);
		}

		private CustomerInvoice mapRow(final ResultSet rs) throws SQLException {
			final var invoice = CustomerInvoice.create()
				.withCustomerNumber(rs.getString("CustomerId"))
				.withCustomerType(fromValue(rs.getString("CustomerType"), INTERNAL_SERVER_ERROR, UNKNOWN_CUSTOMER_TYPE))
				.withFacilityIds(toFacilityIds(rs.getString("FacilityId")))
				.withInvoiceNumber(getNullableLong(rs, "InvoiceNumber"))
				.withInvoiceId(getNullableLong(rs, "InvoiceID"))
				.withJointInvoiceId(getNullableLong(rs, "JointInvoiceid"))
				.withInvoiceDate(toLocalDate(rs.getDate("InvoiceDate")))
				.withInvoiceName(rs.getString("InvoiceName"))
				.withInvoiceType(rs.getString("InvoiceType"))
				.withInvoiceDescription(rs.getString("InvoiceDescription"))
				.withInvoiceStatus(rs.getString("InvoiceStatus"))
				.withOcrNumber(getNullableLong(rs, "OcrNumber"))
				.withDueDate(toLocalDate(rs.getDate("DueDate")))
				.withPeriodFrom(toLocalDate(rs.getDate("periodFrom")))
				.withPeriodTo(toLocalDate(rs.getDate("periodTo")))
				.withTotalAmount(rs.getBigDecimal("TotalAmount"))
				.withAmountVatIncluded(rs.getBigDecimal("AmountVatIncluded"))
				.withAmountVatExcluded(rs.getBigDecimal("AmountVatExcluded"))
				.withVatEligibleAmount(rs.getBigDecimal("VatEligiblaAmount"))
				.withRounding(rs.getBigDecimal("Rounding"))
				.withOrganizationGroup(rs.getString("OrganizationGroup"))
				.withOrganizationNumber(rs.getString("OrganizationId"))
				.withAdministration(rs.getString("Administration"))
				.withStreet(rs.getString("Street"))
				.withPostCode(rs.getString("PostalCode"))
				.withCity(rs.getString("City"))
				.withCareOf(rs.getString("CareOf"))
				.withInvoiceReference(rs.getString("InvoiceReference"))
				.withPdfAvailable(getNullableBoolean(rs, "pdfAvailable"));

			return invoice.withVat(toVat(invoice));
		}

		/**
		 * TotalAmount is the VAT inclusive sum of the invoice rows plus the öre rounding, so TotalAmount - Rounding -
		 * AmountVatExcluded is the VAT. AmountVatIncluded cannot be used instead of TotalAmount - Rounding, since in
		 * Stadsbacken it already includes the rounding and would put the VAT off by it. Null when any of the amounts is
		 * missing.
		 */
		private static BigDecimal toVat(final CustomerInvoice invoice) {
			if (invoice.getTotalAmount() == null || invoice.getRounding() == null || invoice.getAmountVatExcluded() == null) {
				return null;
			}
			return invoice.getTotalAmount().subtract(invoice.getRounding()).subtract(invoice.getAmountVatExcluded());
		}

		/**
		 * The source FacilityId column may pack several facility ids as a comma separated string. Split it into discrete
		 * ids so the response exposes a real list rather than a single comma separated value. The ids are sorted, so the
		 * order is the same whichever statement produced them. Null/blank yields an empty list.
		 */
		private static List<String> toFacilityIds(final String facilityId) {
			return ofNullable(facilityId)
				.map(value -> Arrays.stream(value.split(","))
					.map(String::trim)
					.filter(not(String::isBlank))
					.sorted()
					.toList())
				.orElseGet(List::of);
		}

		private static LocalDate toLocalDate(final java.sql.Date date) {
			return date != null ? date.toLocalDate() : null;
		}

		private static Long getNullableLong(final ResultSet rs, final String columnName) throws SQLException {
			final var value = rs.getLong(columnName);
			return rs.wasNull() ? null : value;
		}

		private static Boolean getNullableBoolean(final ResultSet rs, final String columnName) throws SQLException {
			final var value = rs.getBoolean(columnName);
			return rs.wasNull() ? null : value;
		}
	}
}
