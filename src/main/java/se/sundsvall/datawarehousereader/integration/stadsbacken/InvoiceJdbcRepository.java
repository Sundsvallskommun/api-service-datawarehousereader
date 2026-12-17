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
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import se.sundsvall.datawarehousereader.api.model.invoice.CustomerInvoice;
import se.sundsvall.datawarehousereader.api.model.invoice.CustomerInvoiceResponse;
import se.sundsvall.dept44.models.api.paging.PagingAndSortingMetaData;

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

	/** Stable tie breaker so paging is deterministic when the primary sort column has duplicate values. */
	private static final String TIE_BREAKER_COLUMN = "inner_query.InvoiceNumber";

	/**
	 * Folds the rows of one invoice into one row: distinct facility ids and descriptions are joined by ", ", the period
	 * runs
	 * from the earliest periodFrom to the latest periodTo, and MAX picks the remaining columns, which are the same on every
	 * row. Expects the rows as invoice_rows, ranked by {@link #INVOICE_ROW_RANKS}.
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
	 * Reads one row per invoice and facility/service from fnInvoiceWithPagingAndSort and folds them into one row per
	 * invoice
	 * with {@link #INVOICE_COLUMNS}. The outer query then filters, orders and pages the invoices. This is used instead of
	 * fnInvoiceNumberWithPagingAndSort, which returns the invoices already folded but reads the same data several times
	 * over
	 * and is therefore several times slower.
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

	private final NamedParameterJdbcTemplate jdbcTemplate;

	public InvoiceJdbcRepository(final NamedParameterJdbcTemplate jdbcTemplate) {
		this.jdbcTemplate = jdbcTemplate;
	}

	public CustomerInvoiceResponse getInvoices(final CustomerInvoiceQuery query) {
		final var sortColumns = resolveSortColumns(query.getSortBy());
		final var sortDirection = resolveSortDirection(query.getSortDirection());
		final var metadataSortBy = isSupplied(query.getSortBy()) ? sortColumns : null;
		final var metadataSortDirection = metadataSortBy != null ? sortDirection : null;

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

		return jdbcTemplate.query(sql, parameters,
			new CustomerInvoiceResponseExtractor(query.getPage(), query.getLimit(), metadataSortBy, metadataSortDirection));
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
