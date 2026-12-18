package se.sundsvall.datawarehousereader.service;

import java.time.LocalDate;
import java.time.Month;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import se.sundsvall.datawarehousereader.api.model.invoice.CustomerInvoice;
import se.sundsvall.datawarehousereader.api.model.invoice.CustomerInvoiceParameters;
import se.sundsvall.datawarehousereader.api.model.invoice.CustomerInvoiceResponse;
import se.sundsvall.datawarehousereader.api.model.invoice.InvoiceDetail;
import se.sundsvall.datawarehousereader.api.model.invoice.InvoiceParameters;
import se.sundsvall.datawarehousereader.integration.stadsbacken.CustomerInvoiceQuery;
import se.sundsvall.datawarehousereader.integration.stadsbacken.InvoiceDetailJdbcRepository;
import se.sundsvall.datawarehousereader.integration.stadsbacken.InvoiceJdbcRepository;
import se.sundsvall.datawarehousereader.integration.stadsbacken.InvoiceRepository;
import se.sundsvall.datawarehousereader.integration.stadsbacken.model.invoice.InvoiceEntity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static se.sundsvall.datawarehousereader.service.mapper.InvoiceMapper.toInvoices;

@ExtendWith(MockitoExtension.class)
class InvoiceServiceTest {

	@Mock
	private InvoiceRepository invoiceRepositoryMock;

	@Mock
	private InvoiceDetailJdbcRepository invoiceDetailJdbcRepositoryMock;

	@Mock
	private InvoiceJdbcRepository invoiceJdbcRepositoryMock;

	@InjectMocks
	private InvoiceService service;

	@Captor
	private ArgumentCaptor<InvoiceParameters> parametersCaptor;

	@Captor
	private ArgumentCaptor<Pageable> pageableCaptor;

	@AfterEach
	void tearDown() {
		verifyNoMoreInteractions(invoiceRepositoryMock, invoiceDetailJdbcRepositoryMock, invoiceJdbcRepositoryMock);
	}

	@Test
	void getInvoices_noParameters() {
		final var invoiceNumbers = List.of(1L);
		final var invoiceEntity1 = new InvoiceEntity();
		invoiceEntity1.setInvoiceNumber(1L);
		final var invoiceEntities = List.of(invoiceEntity1);
		final var params = InvoiceParameters.create();

		final var pageable = Pageable.ofSize(params.getLimit()).withPage(params.getPage() - 1);
		final Page<Long> page = new PageImpl<>(invoiceNumbers, pageable, invoiceEntities.size());

		when(invoiceRepositoryMock.findDistinctInvoiceNumbers(eq(params), any(Pageable.class))).thenReturn(page);
		when(invoiceRepositoryMock.findAllByInvoiceNumberIn(invoiceNumbers)).thenReturn(invoiceEntities);

		final var result = service.getInvoices(params);

		verify(invoiceRepositoryMock).findDistinctInvoiceNumbers(eq(params), pageableCaptor.capture());

		assertThat(pageableCaptor.getValue().getPageNumber()).isEqualTo(params.getPage() - 1);
		assertThat(pageableCaptor.getValue().getPageSize()).isEqualTo(params.getLimit());
		assertThat(pageableCaptor.getValue().getSort()).isEqualTo(params.sort());
		assertThat(result.getMetaData().getCount()).isEqualTo(result.getInvoices().size());
		assertThat(result.getMetaData().getLimit()).isEqualTo(params.getLimit());
		assertThat(result.getMetaData().getPage()).isEqualTo(params.getPage());
		assertThat(result.getMetaData().getTotalPages()).isEqualTo(1);
		assertThat(result.getMetaData().getTotalRecords()).isEqualTo(1);
		assertThat(result.getInvoices()).isEqualTo(toInvoices(invoiceEntities));
	}

	@Test
	void getInvoices_sortedAndLimited() {
		final var invoiceNumbers = List.of(1L, 2L);
		final var invoiceEntity1 = new InvoiceEntity();
		invoiceEntity1.setInvoiceNumber(1L);
		final var invoiceEntity2 = new InvoiceEntity();
		invoiceEntity2.setInvoiceNumber(2L);
		final var invoiceEntities = List.of(invoiceEntity1, invoiceEntity2);
		final var params = InvoiceParameters.createWithLimit(125)
			.withCustomerNumber(List.of("12345"))
			.withSortBy(List.of("invoiceDate"))
			.withSortDirection(Sort.Direction.DESC);

		final var pageable = Pageable.ofSize(params.getLimit()).withPage(params.getPage() - 1);
		final Page<Long> page = new PageImpl<>(invoiceNumbers, pageable, invoiceEntities.size());

		when(invoiceRepositoryMock.findDistinctInvoiceNumbers(eq(params), any(Pageable.class))).thenReturn(page);
		when(invoiceRepositoryMock.findAllByInvoiceNumberIn(invoiceNumbers)).thenReturn(invoiceEntities);

		final var result = service.getInvoices(params);

		verify(invoiceRepositoryMock).findDistinctInvoiceNumbers(parametersCaptor.capture(), pageableCaptor.capture());

		assertThat(parametersCaptor.getValue()).isEqualTo(params);
		assertThat(pageableCaptor.getValue().getPageNumber()).isEqualTo(params.getPage() - 1);
		assertThat(pageableCaptor.getValue().getPageSize()).isEqualTo(params.getLimit());
		assertThat(pageableCaptor.getValue().getSort()).isEqualTo(params.sort());
		assertThat(result.getMetaData().getCount()).isEqualTo(2);
		assertThat(result.getMetaData().getLimit()).isEqualTo(125);
		assertThat(result.getMetaData().getPage()).isEqualTo(1);
		assertThat(result.getMetaData().getTotalPages()).isEqualTo(1);
		assertThat(result.getMetaData().getTotalRecords()).isEqualTo(2);
		assertThat(result.getInvoices()).hasSameElementsAs(toInvoices(Map.of(
			1L, List.of(invoiceEntity1),
			2L, List.of(invoiceEntity2))));
	}

	@Test
	void getInvoicesForCustomer_enrichesEachInvoiceWithDetails() {
		final var organizationA = "5565027223";
		final var organizationB = "5564786647";
		final var invoiceA = 295334999L;
		final var invoiceB = 60003118415L;

		final var parameters = CustomerInvoiceParameters.create()
			.withCustomerNumbers(List.of("123456"))
			.withOrganizationIds(List.of("5565027223", "5564786647"))
			.withFacilityIds(List.of("123456789012345670", "123456789012345671"))
			.withStatus("Betalad")
			.withPeriodFrom(LocalDate.of(2025, Month.JANUARY, 1))
			.withPeriodTo(LocalDate.of(2025, Month.DECEMBER, 31))
			.withSortBy(List.of("periodFrom", "InvoiceDate"))
			.withSortDirection(Sort.Direction.DESC);
		parameters.setPage(2);
		parameters.setLimit(5);

		final var first = CustomerInvoice.create()
			.withInvoiceNumber(invoiceA)
			.withOrganizationNumber(organizationA);
		final var second = CustomerInvoice.create()
			.withInvoiceNumber(invoiceB)
			.withOrganizationNumber(organizationB);
		final var jdbcResponse = CustomerInvoiceResponse.create().withInvoices(List.of(first, second));

		final var detailA = InvoiceDetail.create()
			.withOrganizationNumber(organizationA)
			.withInvoiceNumber(invoiceA);
		final var detailB = InvoiceDetail.create()
			.withOrganizationNumber(organizationB)
			.withInvoiceNumber(invoiceB);

		when(invoiceJdbcRepositoryMock.getInvoices(any(CustomerInvoiceQuery.class))).thenReturn(jdbcResponse);
		when(invoiceDetailJdbcRepositoryMock.getInvoiceDetails(List.of(invoiceA, invoiceB)))
			.thenReturn(List.of(detailA, detailB));

		final var result = service.getInvoicesForCustomer(parameters);

		assertThat(result).isSameAs(jdbcResponse);
		assertThat(result.getInvoices().getFirst().getDetails()).containsExactly(detailA);
		assertThat(result.getInvoices().get(1).getDetails()).containsExactly(detailB);

		final var queryCaptor = ArgumentCaptor.forClass(CustomerInvoiceQuery.class);
		verify(invoiceJdbcRepositoryMock).findInvoicesInView(any(CustomerInvoiceQuery.class));
		verify(invoiceJdbcRepositoryMock).getInvoices(queryCaptor.capture());
		final var query = queryCaptor.getValue();
		assertThat(query.getPage()).isEqualTo(2);
		assertThat(query.getLimit()).isEqualTo(5);
		assertThat(query.getCustomerIds()).isEqualTo("123456");
		assertThat(query.getOrganizationIds()).isEqualTo("5565027223,5564786647");
		assertThat(query.getFacilityIds()).isEqualTo("123456789012345670,123456789012345671");
		assertThat(query.getStatus()).isEqualTo("Betalad");
		assertThat(query.getPeriodFrom()).isEqualTo(LocalDate.of(2025, Month.JANUARY, 1));
		assertThat(query.getPeriodTo()).isEqualTo(LocalDate.of(2025, Month.DECEMBER, 31));
		assertThat(query.getSortBy()).isEqualTo(List.of("periodFrom", "InvoiceDate"));
		assertThat(query.getSortDirection()).isEqualTo(Sort.Direction.DESC);
		verify(invoiceDetailJdbcRepositoryMock).getInvoiceDetails(List.of(invoiceA, invoiceB));
	}

	@Test
	void getInvoicesForCustomer_joinsMultipleCustomerNumbers() {
		final var parameters = CustomerInvoiceParameters.create()
			.withCustomerNumbers(List.of("123456", "600606"));

		when(invoiceJdbcRepositoryMock.getInvoices(any(CustomerInvoiceQuery.class)))
			.thenReturn(CustomerInvoiceResponse.create().withInvoices(List.of()));

		service.getInvoicesForCustomer(parameters);

		final var queryCaptor = ArgumentCaptor.forClass(CustomerInvoiceQuery.class);
		verify(invoiceJdbcRepositoryMock).findInvoicesInView(any(CustomerInvoiceQuery.class));
		verify(invoiceJdbcRepositoryMock).getInvoices(queryCaptor.capture());
		final var query = queryCaptor.getValue();
		assertThat(query.getCustomerIds()).isEqualTo("123456,600606");
		assertThat(query.getOrganizationIds()).isNull();
		assertThat(query.getFacilityIds()).isNull();
		assertThat(query.getStatus()).isNull();
		assertThat(query.getInvoiceNumbers()).isNull();
		assertThat(query.getPage()).isEqualTo(1);
		assertThat(query.getLimit()).isEqualTo(100);
	}

	@Test
	void getInvoicesForCustomer_joinsInvoiceNumbers() {
		final var parameters = CustomerInvoiceParameters.create()
			.withCustomerNumbers(List.of("123456"))
			.withInvoiceNumbers(List.of(295334999L, 60003118415L));

		when(invoiceJdbcRepositoryMock.getInvoices(any(CustomerInvoiceQuery.class)))
			.thenReturn(CustomerInvoiceResponse.create().withInvoices(List.of()));

		service.getInvoicesForCustomer(parameters);

		final var queryCaptor = ArgumentCaptor.forClass(CustomerInvoiceQuery.class);
		verify(invoiceJdbcRepositoryMock).findInvoicesInView(any(CustomerInvoiceQuery.class));
		verify(invoiceJdbcRepositoryMock).getInvoices(queryCaptor.capture());
		assertThat(queryCaptor.getValue().getInvoiceNumbers()).isEqualTo("295334999,60003118415");
	}

	@Test
	void getInvoicesForCustomer_emptyPage_doesNotCallDetailRepository() {
		final var parameters = CustomerInvoiceParameters.create().withCustomerNumbers(List.of("123456"));
		final var emptyResponse = CustomerInvoiceResponse.create().withInvoices(List.of());

		when(invoiceJdbcRepositoryMock.getInvoices(any(CustomerInvoiceQuery.class)))
			.thenReturn(emptyResponse);

		final var result = service.getInvoicesForCustomer(parameters);

		assertThat(result.getInvoices()).isEmpty();
		verify(invoiceJdbcRepositoryMock).findInvoicesInView(any(CustomerInvoiceQuery.class));
		verify(invoiceJdbcRepositoryMock).getInvoices(any(CustomerInvoiceQuery.class));
	}

	@Test
	void getInvoicesForCustomer_invoiceWithNoDetails_setsEmptyList() {
		final var parameters = CustomerInvoiceParameters.create().withCustomerNumbers(List.of("123456"));
		final var invoice = CustomerInvoice.create()
			.withInvoiceNumber(1L)
			.withOrganizationNumber("orgX");

		when(invoiceJdbcRepositoryMock.getInvoices(any(CustomerInvoiceQuery.class)))
			.thenReturn(CustomerInvoiceResponse.create().withInvoices(List.of(invoice)));
		when(invoiceDetailJdbcRepositoryMock.getInvoiceDetails(List.of(1L)))
			.thenReturn(List.of());

		final var result = service.getInvoicesForCustomer(parameters);

		assertThat(result.getInvoices().getFirst().getDetails()).isEmpty();
		verify(invoiceJdbcRepositoryMock).findInvoicesInView(any(CustomerInvoiceQuery.class));
		verify(invoiceJdbcRepositoryMock).getInvoices(any(CustomerInvoiceQuery.class));
		verify(invoiceDetailJdbcRepositoryMock).getInvoiceDetails(List.of(1L));
	}

	@Test
	void getInvoicesForCustomer_nullInvoiceNumber_setsEmptyListWithoutQueryingDetails() {
		final var parameters = CustomerInvoiceParameters.create().withCustomerNumbers(List.of("123456"));
		final var invoice = CustomerInvoice.create().withOrganizationNumber("orgX");

		when(invoiceJdbcRepositoryMock.getInvoices(any(CustomerInvoiceQuery.class)))
			.thenReturn(CustomerInvoiceResponse.create().withInvoices(List.of(invoice)));

		final var result = service.getInvoicesForCustomer(parameters);

		assertThat(result.getInvoices().getFirst().getDetails()).isEmpty();
		verify(invoiceJdbcRepositoryMock).findInvoicesInView(any(CustomerInvoiceQuery.class));
		verify(invoiceJdbcRepositoryMock).getInvoices(any(CustomerInvoiceQuery.class));
	}

	@Test
	void getInvoicesForCustomer_nullInvoiceList_doesNotCallDetailRepository() {
		final var parameters = CustomerInvoiceParameters.create().withCustomerNumbers(List.of("123456"));

		when(invoiceJdbcRepositoryMock.getInvoices(any(CustomerInvoiceQuery.class)))
			.thenReturn(CustomerInvoiceResponse.create());

		final var result = service.getInvoicesForCustomer(parameters);

		assertThat(result.getInvoices()).isNull();
		verify(invoiceJdbcRepositoryMock).findInvoicesInView(any(CustomerInvoiceQuery.class));
		verify(invoiceJdbcRepositoryMock).getInvoices(any(CustomerInvoiceQuery.class));
	}

	@Test
	void getInvoicesForCustomer_answeredByView_doesNotReadAllInvoices() {
		final var invoiceNumber = 295334999L;
		final var parameters = CustomerInvoiceParameters.create()
			.withCustomerNumbers(List.of("123456"))
			.withInvoiceNumbers(List.of(invoiceNumber));
		final var viewResponse = CustomerInvoiceResponse.create()
			.withInvoices(List.of(CustomerInvoice.create().withInvoiceNumber(invoiceNumber)));
		final var detail = InvoiceDetail.create().withInvoiceNumber(invoiceNumber);

		when(invoiceJdbcRepositoryMock.findInvoicesInView(any(CustomerInvoiceQuery.class))).thenReturn(Optional.of(viewResponse));
		when(invoiceDetailJdbcRepositoryMock.getInvoiceDetails(List.of(invoiceNumber))).thenReturn(List.of(detail));

		final var result = service.getInvoicesForCustomer(parameters);

		assertThat(result).isSameAs(viewResponse);
		assertThat(result.getInvoices().getFirst().getDetails()).containsExactly(detail);
		verify(invoiceJdbcRepositoryMock).findInvoicesInView(any(CustomerInvoiceQuery.class));
		verify(invoiceDetailJdbcRepositoryMock).getInvoiceDetails(List.of(invoiceNumber));
	}

	@Test
	void getInvoiceDetails_noMatch() {
		var organizationNumber = "1234567890";
		var invoiceNumber = 987654L;

		when(invoiceDetailJdbcRepositoryMock.getInvoiceDetails(organizationNumber, invoiceNumber)).thenReturn(List.of());

		var result = service.getInvoiceDetails(organizationNumber, invoiceNumber);

		assertThat(result).isEmpty();
		verify(invoiceDetailJdbcRepositoryMock).getInvoiceDetails(organizationNumber, invoiceNumber);
	}

	@Test
	void getInvoiceDetails_found() {
		var organizationNumber = "1234567890";
		var invoiceNumber = 987654L;

		var invoiceDetail = InvoiceDetail.create().withInvoiceNumber(invoiceNumber);

		when(invoiceDetailJdbcRepositoryMock.getInvoiceDetails(organizationNumber, invoiceNumber)).thenReturn(List.of(invoiceDetail));

		var result = service.getInvoiceDetails(organizationNumber, invoiceNumber);

		assertThat(result).containsExactly(invoiceDetail);

		verify(invoiceDetailJdbcRepositoryMock).getInvoiceDetails(organizationNumber, invoiceNumber);
	}
}
