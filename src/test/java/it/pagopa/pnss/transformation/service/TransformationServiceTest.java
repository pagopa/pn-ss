package it.pagopa.pnss.transformation.service;

import it.pagopa.pn.library.exceptions.PnSpapiPermanentErrorException;
import it.pagopa.pn.library.sign.configurationproperties.PnSignServiceConfigurationProperties;
import it.pagopa.pn.library.sign.pojo.PnSignDocumentResponse;
import it.pagopa.pn.library.sign.service.impl.PnSignProviderService;
import it.pagopa.pn.safestorage.generated.openapi.server.v1.dto.*;
import it.pagopa.pnss.common.DocTypesConstant;
import it.pagopa.pnss.common.client.DocumentClientCall;
import it.pagopa.pnss.common.exception.SqsClientException;
import it.pagopa.pnss.common.service.EventBridgeService;
import it.pagopa.pnss.common.service.SqsService;
import it.pagopa.pnss.configuration.TransformationConfig;
import it.pagopa.pnss.configurationproperties.PnSsConfig;
import it.pagopa.pnss.testutils.annotation.SpringBootTestWebEnv;
import it.pagopa.pnss.transformation.model.dto.S3EventNotificationDetail;
import it.pagopa.pnss.transformation.model.dto.S3EventNotificationMessage;
import it.pagopa.pnss.transformation.model.dto.S3Object;
import lombok.CustomLog;
import org.bouncycastle.cert.jcajce.JcaCertStore;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.cms.CMSProcessableByteArray;
import org.bouncycastle.cms.CMSSignedDataGenerator;
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.apache.commons.codec.binary.Base64;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import static it.pagopa.pnss.common.constant.Constant.PRELOADED;
import static it.pagopa.pnss.common.constant.Constant.STAGED;
import static it.pagopa.pnss.configurationproperties.TransformationProperties.*;
import static it.pagopa.pnss.transformation.utils.TransformationUtils.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@SpringBootTestWebEnv
@CustomLog
class TransformationServiceTest {

    @MockitoSpyBean
    private TransformationService transformationService;
    @MockitoBean
    private DocumentClientCall documentClientCall;
    @Autowired
    private PnSsConfig pnSsConfig;
    @Autowired
    private S3Client s3TestClient;
    @Autowired
    private PnSignServiceConfigurationProperties pnSignServiceConfigurationProperties;
    @MockitoSpyBean
    private SqsService sqsService;
    @MockitoSpyBean
    private S3Service s3Service;
    @Autowired
    private SqsAsyncClient sqsAsyncClient;
    @MockitoSpyBean
    private TransformationConfig transformationConfig;
    @MockitoSpyBean
    private EventBridgeService eventBridgeService;
    @MockitoSpyBean
    private PnSignProviderService pnSignProviderService;
    @Value("${pn.ss.transformation.dummy-delay}")
    private Integer dummyDelay;
    private final String FILE_KEY = "FILE_KEY";
    private static final String SIGN_AND_TIMEMARK = "SIGN_AND_TIMEMARK";
    private static final String SIGN = "SIGN";
    private static final String DUMMY = "DUMMY";
    private static final String RASTERIZATION = "RASTER";
    private static final String NORMALIZATION = "NORMALIZATION";
    private static final String QUEUE_NAME="queue";


    @BeforeEach
    void initialize() {
        putObjectInBucket(FILE_KEY, pnSsConfig.getBucket().getStageName(), new byte[10]);
    }

    @AfterEach
    void clean() {
        deleteObjectInBucket(FILE_KEY, pnSsConfig.getBucket().getHotName());
        deleteObjectInBucket(FILE_KEY, pnSsConfig.getBucket().getStageName());
    }

    @Test
    void handleEvent_FirstTransformation_Ok() {
        //GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        String nextTransformation = SIGN_AND_TIMEMARK;
        S3EventNotificationMessage record = createS3Event(OBJECT_CREATED_PUT_EVENT);
        TransformationMessage expectedMessage = createTransformationMessage(nextTransformation, sourceBucket, contentType);

        //WHEN
        mockGetDocument(contentType, STAGED, List.of(nextTransformation));
        when(s3Service.putObjectTagging(anyString(), anyString(), any())).thenReturn(Mono.empty());
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).verifyComplete();
        verify(sqsService).send(any(), eq(expectedMessage));
    }

    @Test
    void handleEvent_FirstTransformation_ObjectHasMoreVersions_Ok() {
        //GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        String nextTransformation = SIGN_AND_TIMEMARK;
        S3EventNotificationMessage record = createS3Event(OBJECT_CREATED_PUT_EVENT);
        TransformationMessage expectedMessage = createTransformationMessage(nextTransformation, sourceBucket, contentType);

        //WHEN
        mockGetDocument(contentType, STAGED, List.of(nextTransformation));
        when(s3Service.putObjectTagging(anyString(), anyString(), any())).thenReturn(Mono.empty());
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).verifyComplete();
        verify(sqsService).send(any(), eq(expectedMessage));
    }

    @Test
    void handleEvent_AllTransformationsApplied_Ok() {
        //GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        String lastTransformation = DUMMY;
        S3EventNotificationMessage record = createS3Event(OBJECT_TAGGING_PUT_EVENT);

        // Simuliamo il fatto che l'ultima trasformazione è stata applicata.
        Tag tag = Tag.builder().key("Transformation-" + lastTransformation).value("OK").build();
        s3TestClient.putObjectTagging(builder -> builder.key(FILE_KEY).bucket(sourceBucket).tagging(Tagging.builder().tagSet(tag).build()));

        //WHEN
        mockGetDocument(contentType, STAGED, List.of(SIGN_AND_TIMEMARK, lastTransformation));
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).verifyComplete();
        verify(s3Service).getObject(FILE_KEY, sourceBucket);
        verify(s3Service).putObject(eq(FILE_KEY), any(), eq(contentType), eq(pnSsConfig.getBucket().getHotName()));
    }

    // Tutte le trasformazioni sono applicate, ma il file è già presente nel bucket finale.
    // Controlliamo che il meccanismo di idempotenza funzioni (il file non deve essere caricato di nuovo).
    @Test
    void handleEvent_AllTransformationsApplied_Idempotence_Ok() {
        //GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        String lastTransformation = DUMMY;
        S3EventNotificationMessage record = createS3Event(OBJECT_TAGGING_PUT_EVENT);

        // Simuliamo che l'ultima trasformazione è stata applicata.
        Tag tag = Tag.builder().key("Transformation-" + lastTransformation).value("OK").build();
        s3TestClient.putObjectTagging(builder -> builder.key(FILE_KEY).bucket(sourceBucket).tagging(Tagging.builder().tagSet(tag).build()));
        // Simuliamo che il file è già presente nel bucket finale
        putObjectInBucket(FILE_KEY, pnSsConfig.getBucket().getHotName(),  new byte[10]);

        //WHEN
        mockGetDocument(contentType, STAGED, List.of(SIGN_AND_TIMEMARK, lastTransformation));
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).verifyComplete();
        verify(s3Service, never()).getObject(anyString(), anyString());
        verify(s3Service, never()).putObject(anyString(), any(), anyString(), anyString());
    }

    @Test
    void handleEvent_InvalidTransformation_Ko() {
        //GIVEN
        String contentType = "application/pdf";
        S3EventNotificationMessage record = createS3Event(OBJECT_CREATED_PUT_EVENT);

        //WHEN
        mockGetDocument(contentType, STAGED, List.of("NONE"));
        when(s3Service.putObjectTagging(anyString(), anyString(), any())).thenReturn(Mono.empty());
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).expectError(IllegalArgumentException.class).verify();
    }

    @Test
    void handleEvent_S3_Ko() {
        //GIVEN
        String contentType = "application/pdf";
        S3EventNotificationMessage record = createS3Event(OBJECT_CREATED_PUT_EVENT, "FAKE");

        //WHEN
        mockGetDocument(contentType, STAGED, List.of(SIGN_AND_TIMEMARK));
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).verifyComplete();
    }

    @Test
    void handleEvent_Sqs_Ko() {
        //GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        String nextTransformation = SIGN_AND_TIMEMARK;
        S3EventNotificationMessage record = createS3Event(OBJECT_CREATED_PUT_EVENT);
        TransformationMessage expectedMessage = createTransformationMessage(nextTransformation, sourceBucket, contentType);

        //WHEN
        mockGetDocument(contentType, STAGED, List.of(nextTransformation));
        when(transformationConfig.getTransformationQueueName(SIGN_AND_TIMEMARK)).thenReturn("fake-queue");
        when(s3Service.putObjectTagging(anyString(), anyString(), any())).thenReturn(Mono.empty());
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).expectError(SqsClientException.class).verify();
        verify(sqsService).send(any(), eq(expectedMessage));
    }

    @Test
    void handleEvent_InProgressTagNotFirstInAlphabeticalOrder_Skip() {
        //GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        List<String> transformations = List.of(DUMMY, RASTERIZATION, SIGN_AND_TIMEMARK);
        S3EventNotificationMessage record = createS3Event(OBJECT_TAGGING_PUT_EVENT);

        //WHEN
        mockGetObjectTaggingSortedByKey(sourceBucket,
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + DUMMY).value(OK).build(),
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + RASTERIZATION).value(TRANSFORMATION_IN_PROGRESS).build());
        mockGetDocument(contentType, STAGED, transformations);
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).verifyComplete();
        verify(sqsService, never()).send(anyString(), any());
        verify(s3Service, never()).putObjectTagging(anyString(), anyString(), any());
    }

    @Test
    void handleEvent_InProgressTagFirstInAlphabeticalOrder_Skip() {
        //GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        List<String> transformations = List.of(RASTERIZATION, DUMMY, SIGN_AND_TIMEMARK);
        S3EventNotificationMessage record = createS3Event(OBJECT_TAGGING_PUT_EVENT);

        //WHEN
        mockGetObjectTaggingSortedByKey(sourceBucket,
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + RASTERIZATION).value(OK).build(),
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + DUMMY).value(TRANSFORMATION_IN_PROGRESS).build());
        mockGetDocument(contentType, STAGED, transformations);
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).verifyComplete();
        verify(sqsService, never()).send(anyString(), any());
        verify(s3Service, never()).putObjectTagging(anyString(), anyString(), any());
    }

    @Test
    void handleEvent_LastTransformationInProgress_Skip() {
        //GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        List<String> transformations = List.of(RASTERIZATION, DUMMY, SIGN_AND_TIMEMARK);
        S3EventNotificationMessage record = createS3Event(OBJECT_TAGGING_PUT_EVENT);

        //WHEN
        mockGetObjectTaggingSortedByKey(sourceBucket,
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + RASTERIZATION).value(OK).build(),
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + DUMMY).value(OK).build(),
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + SIGN_AND_TIMEMARK).value(TRANSFORMATION_IN_PROGRESS).build());
        mockGetDocument(contentType, STAGED, transformations);
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).verifyComplete();
        verify(sqsService, never()).send(anyString(), any());
        verify(s3Service, never()).putObject(anyString(), any(), anyString(), eq(pnSsConfig.getBucket().getStageName()));
    }

    @Test
    void handleEvent_CompletedTagsOnly_PublishesNextTransformationInChainOrder() {
        //GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        List<String> transformations = List.of(DUMMY, RASTERIZATION, SIGN_AND_TIMEMARK);
        S3EventNotificationMessage record = createS3Event(OBJECT_TAGGING_PUT_EVENT);
        TransformationMessage expectedMessage = createTransformationMessage(SIGN_AND_TIMEMARK, sourceBucket, contentType);

        //WHEN
        mockGetObjectTaggingSortedByKey(sourceBucket,
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + DUMMY).value(OK).build(),
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + RASTERIZATION).value(OK).build());
        mockGetDocument(contentType, STAGED, transformations);
        when(s3Service.putObjectTagging(anyString(), anyString(), any())).thenReturn(Mono.empty());
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).verifyComplete();
        verify(sqsService).send(any(), eq(expectedMessage));
    }

    @Test
    void handleEvent_ErrorTagWithCompletedTags_SendsUnavailabilityEvent() {
        //GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        List<String> transformations = List.of(DUMMY, RASTERIZATION, SIGN_AND_TIMEMARK);
        S3EventNotificationMessage record = createS3Event(OBJECT_TAGGING_PUT_EVENT);

        //WHEN
        mockGetObjectTaggingSortedByKey(sourceBucket,
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + DUMMY).value(OK).build(),
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + RASTERIZATION).value(ERROR).build());
        mockGetDocument(contentType, STAGED, transformations);
        doReturn(Mono.empty()).when(eventBridgeService).putSingleEvent(any());
        var testMono = transformationService.handleS3Event(record);

        //THEN
        StepVerifier.create(testMono).verifyComplete();
        verify(eventBridgeService).putSingleEvent(any());
        verify(sqsService, never()).send(anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/pdf", "application/xml", "other"})
    void signAndTimemark_Ok(String contentType) {
        //GIVEN
        String bucket = pnSsConfig.getBucket().getStageName();
        Tag tag = Tag.builder().key(TRANSFORMATION_TAG_PREFIX + SIGN_AND_TIMEMARK).value(OK).build();
        Tagging expectedTagging = Tagging.builder().tagSet(tag).build();

        //WHEN
        mockSignCalls();
        var testMono = transformationService.signAndTimemarkTransformation(createTransformationMessage(SIGN_AND_TIMEMARK, bucket, contentType), true,QUEUE_NAME);

        //THEN
        StepVerifier.create(testMono).expectNextMatches(PutObjectResponse.class::isInstance).verifyComplete();
        verify(s3Service).getObject(FILE_KEY, bucket);
        verifyPnSignProviderCalls(contentType, true);
        verify(s3Service).putObject(eq(FILE_KEY), any(), eq(contentType), eq(bucket), eq(expectedTagging));
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/pdf", "application/xml", "other"})
    void sign_Ok(String contentType) {
        //GIVEN
        String bucket = pnSsConfig.getBucket().getStageName();
        Tag tag = Tag.builder().key(TRANSFORMATION_TAG_PREFIX + SIGN).value(OK).build();
        Tagging expectedTagging = Tagging.builder().tagSet(tag).build();

        //WHEN
        mockSignCalls();
        var testMono = transformationService.signAndTimemarkTransformation(createTransformationMessage(SIGN, bucket, contentType), false,QUEUE_NAME);

        //THEN
        StepVerifier.create(testMono).expectNextMatches(PutObjectResponse.class::isInstance).verifyComplete();
        verify(s3Service).getObject(FILE_KEY, bucket);
        verifyPnSignProviderCalls(contentType, false);
        verify(s3Service).putObject(eq(FILE_KEY), any(), eq(contentType), eq(bucket), eq(expectedTagging));
    }

    @ParameterizedTest
    @MethodSource("provideSignAndTimemarkArgs")
    void signAndTimemark_Idempotence_Ok(String transformationType, boolean marcatura) {
        //GIVEN
        String contentType = "application/pdf";
        String bucket = pnSsConfig.getBucket().getStageName();
        Tag tag = Tag.builder().key(TRANSFORMATION_TAG_PREFIX + transformationType).value(OK).build();
        s3TestClient.putObjectTagging(builder -> builder.tagging(Tagging.builder().tagSet(tag).build()).key(FILE_KEY).bucket(bucket));

        //WHEN
        mockSignCalls();
        var testMono = transformationService.signAndTimemarkTransformation(createTransformationMessage(transformationType, bucket, contentType), marcatura,QUEUE_NAME);

        //THEN
        StepVerifier.create(testMono).expectNextMatches(Objects::nonNull).verifyComplete();
        verify(s3Service).getObject(FILE_KEY, bucket);
        verifyPnSignProviderCalls(contentType, marcatura);
        verify(s3Service, never()).putObject(anyString(), any(), anyString(), anyString(), any());
    }

    // Eccezione permanente. Ci aspettiamo che venga applicato il tag Tranformation-xxx=ERROR e che l'operazione dia segnale di completamento.
    @ParameterizedTest
    @MethodSource("provideSignAndTimemarkArgs")
    void signAndTimemark_SignProvider_Ko(String transformationType, boolean marcatura) {
        //GIVEN
        String contentType = "application/pdf";
        String bucket = pnSsConfig.getBucket().getStageName();
        Tag tag = Tag.builder().key(TRANSFORMATION_TAG_PREFIX + transformationType).value(ERROR).build();
        Tagging expectedTagging = Tagging.builder().tagSet(tag).build();

        //WHEN
        doReturn(Mono.error(new PnSpapiPermanentErrorException("Permanent exception"))).when(pnSignProviderService).signPdfDocument(any(), any());
        var testMono = transformationService.signAndTimemarkTransformation(createTransformationMessage(transformationType, bucket, contentType), marcatura,QUEUE_NAME);

        //THEN
        StepVerifier.create(testMono).expectNextMatches(Objects::nonNull).verifyComplete();
        verify(s3Service).getObject(FILE_KEY, bucket);
        verify(s3Service).putObjectTagging(FILE_KEY, bucket, expectedTagging);
        verify(s3Service, never()).putObject(anyString(), any(), anyString(), anyString(), any());
    }

    @ParameterizedTest
    @MethodSource("provideSignAndTimemarkArgs")
    void signAndTimemark_S3_Ko(String transformationType, boolean marcatura) {
        //GIVEN
        String bucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";

        //WHEN
        mockSignCalls();
        var testMono = transformationService.signAndTimemarkTransformation(createTransformationMessage(transformationType, bucket, contentType, "FAKE"), marcatura,QUEUE_NAME);

        //THEN
        StepVerifier.create(testMono).expectNextCount(1).verifyComplete();
    }

    @Test
    void dummy_Ok() {
        //GIVEN
        String bucket = pnSsConfig.getBucket().getStageName();
        Tag tag = Tag.builder().key(TRANSFORMATION_TAG_PREFIX + DUMMY).value(OK).build();
        Tagging expectedTagging = Tagging.builder().tagSet(tag).build();

        //WHEN
        var testMono = transformationService.dummyTransformation(createTransformationMessage(DUMMY, bucket, null));

        //THEN
        StepVerifier.create(testMono)
                .expectSubscription()
                .expectNoEvent(Duration.ofMillis(dummyDelay))
                .thenAwait(Duration.ofMillis(2))
                .expectNextMatches(PutObjectTaggingResponse.class::isInstance)
                .verifyComplete();
        verify(s3Service).putObjectTagging(FILE_KEY, bucket, expectedTagging);
    }

    @Test
    void dummy_Idempotence_Ok() {
        //GIVEN
        String bucket = pnSsConfig.getBucket().getStageName();
        Tag tag = Tag.builder().key(TRANSFORMATION_TAG_PREFIX + DUMMY).value(OK).build();
        s3TestClient.putObjectTagging(builder -> builder.tagging(Tagging.builder().tagSet(tag).build()).key(FILE_KEY).bucket(bucket));

        //WHEN
        var testMono = transformationService.dummyTransformation(createTransformationMessage(DUMMY, bucket, null));

        //THEN
        StepVerifier.create(testMono).verifyComplete();
        verify(s3Service, never()).putObjectTagging(anyString(), anyString(), any());
    }

    @Test
    void dummy_S3_Ko() {
        //GIVEN
        String bucket = pnSsConfig.getBucket().getStageName();

        //WHEN
        var testMono = transformationService.dummyTransformation(createTransformationMessage(DUMMY, bucket, null, "FAKE"));

        //THEN
        StepVerifier.create(testMono).expectError(NoSuchKeyException.class).verify();
    }

    //questo test è SOLO per il metodo handleNextTransformation, non testa tutto il flusso ne i tag, ma solo la catena
    @ParameterizedTest
    @MethodSource("handleNextTransformationArgs")
    void handleNextTransformation_Chain_Ok(List<String> transformations, String currentTransformation) {
        //GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        int currentIndex = transformations.indexOf(currentTransformation);
        boolean isLastTransformation = currentIndex == transformations.size() - 1;

        putObjectInBucket(FILE_KEY, sourceBucket, new byte[10]);

        // WHEN
        doReturn(Mono.empty()).when(s3Service).putObjectTagging(anyString(), anyString(), any());
        Mono<Void> transformationMono = invokeHandleNextTransformation(TRANSFORMATION_TAG_PREFIX + currentTransformation, FILE_KEY, sourceBucket, transformations, contentType);
        //THEN
        // nessun errore nella creazione dell'oggetto
        StepVerifier.create(transformationMono).verifyComplete();
        if (!isLastTransformation) {
            // controlla che sia stato pubblicato il messaggio della prossima trasformazione
            ArgumentCaptor<TransformationMessage> messageCaptor = ArgumentCaptor.forClass(TransformationMessage.class);
            verify(sqsService, times(1)).send(any(), messageCaptor.capture());

            TransformationMessage sentMessage = messageCaptor.getValue();
            assertNotNull(sentMessage);
            assertEquals(transformations.get(currentIndex + 1), sentMessage.getTransformationType());

            // il file non deve essere caricato nel bucket finale (solo alla fine dell'ultima)
            verify(s3Service, never()).putObject(any(), any(), any(), eq(pnSsConfig.getBucket().getHotName()));
        } else {
            // ultima trasformazione: il file deve essere caricato nel bucket finale
            verify(s3Service, times(1)).putObject(eq(FILE_KEY), any(), eq(contentType), eq(pnSsConfig.getBucket().getHotName()));
        }
    }

    @Test
    void handleS3Event_TagSetAppliedCorrectly() {
        // GIVEN
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        List<String> transformations = List.of("DUMMY", "NORMALIZATION", "SIGN");
        String currentTransformation = "NORMALIZATION";
        TransformationMessage expectedMessage = createTransformationMessage(currentTransformation, sourceBucket, contentType);
        S3EventNotificationMessage record = createS3Event(OBJECT_TAGGING_PUT_EVENT);
        Tag existingTag = Tag.builder().key("Transformation-DUMMY").value("OK").build();
        s3TestClient.putObjectTagging(builder -> builder.key(FILE_KEY).bucket(sourceBucket).tagging(Tagging.builder().tagSet(existingTag).build()));
        mockGetDocument(contentType, STAGED, transformations);
        // WHEN
        var testMono = transformationService.handleS3Event(record);
        StepVerifier.create(testMono).verifyComplete();

        var appliedTags = s3TestClient.getObjectTagging(builder -> builder.key(FILE_KEY).bucket(sourceBucket)).tagSet();
        log.info("appliesTag = {}",appliedTags);
        // THEN
        verify(sqsService).send(any(), eq(expectedMessage));

        //verifiche per il tag set applicato sia corretto: DUMMY=OK, NORMALIZATION=IN_PROGRESS, SIGN non presente
        assertEquals(2, appliedTags.size(), "Devono esserci solo 2 tag");
        assertEquals("Transformation-DUMMY", appliedTags.get(0).key());
        assertEquals("OK", appliedTags.get(0).value());
        assertEquals("Transformation-NORMALIZATION", appliedTags.get(1).key());
        assertEquals(TRANSFORMATION_IN_PROGRESS, appliedTags.get(1).value());
    }

    @Test
    void handleEvent_TransformationOutputWithoutTags_PreviousVersionInProgress_Skip() {
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        tagLatestVersion(sourceBucket, Tag.builder().key(TRANSFORMATION_TAG_PREFIX + NORMALIZATION).value(TRANSFORMATION_IN_PROGRESS).build());
        putObjectInBucket(FILE_KEY, sourceBucket, new byte[20]);
        mockGetDocument("application/pdf", STAGED, List.of(NORMALIZATION));

        var testMono = transformationService.handleS3Event(createS3Event(OBJECT_CREATED_PUT_EVENT));

        StepVerifier.create(testMono).verifyComplete();
        verify(s3Service).listObjectVersions(FILE_KEY, sourceBucket);
        verify(sqsService, never()).send(anyString(), any());
        verify(s3Service, never()).putObjectTagging(anyString(), anyString(), any());
    }

    @Test
    void handleEvent_TransformationOutputWithoutTags_PreviousVersionOk_Skip() {
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        tagLatestVersion(sourceBucket, Tag.builder().key(TRANSFORMATION_TAG_PREFIX + NORMALIZATION).value(OK).build());
        putObjectInBucket(FILE_KEY, sourceBucket, new byte[20]);
        mockGetDocument("application/pdf", STAGED, List.of(NORMALIZATION));

        var testMono = transformationService.handleS3Event(createS3Event(OBJECT_CREATED_PUT_EVENT));

        StepVerifier.create(testMono).verifyComplete();
        verify(sqsService, never()).send(anyString(), any());
        verify(s3Service, never()).putObjectTagging(anyString(), anyString(), any());
    }

    @Test
    void handleEvent_TransformationOutputWithoutTags_NotFirstInChain_Skip() {
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        tagLatestVersion(sourceBucket,
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + RASTERIZATION).value(OK).build(),
                Tag.builder().key(TRANSFORMATION_TAG_PREFIX + NORMALIZATION).value(TRANSFORMATION_IN_PROGRESS).build());
        putObjectInBucket(FILE_KEY, sourceBucket, new byte[20]);
        mockGetDocument("application/pdf", STAGED, List.of(RASTERIZATION, NORMALIZATION));

        var testMono = transformationService.handleS3Event(createS3Event(OBJECT_CREATED_PUT_EVENT));

        StepVerifier.create(testMono).verifyComplete();
        verify(sqsService, never()).send(anyString(), any());
        verify(s3Service, never()).putObjectTagging(anyString(), anyString(), any());
    }

    @Test
    void handleEvent_NewVersionWithoutTags_MultipleVersionsWithoutTransformationTags_Skip() {
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        putObjectInBucket(FILE_KEY, sourceBucket, new byte[20]);
        mockGetDocument("application/pdf", STAGED, List.of(NORMALIZATION, SIGN));

        var testMono = transformationService.handleS3Event(createS3Event(OBJECT_CREATED_PUT_EVENT));

        StepVerifier.create(testMono).verifyComplete();
        verify(sqsService, never()).send(anyString(), any());
        verify(s3Service, never()).putObjectTagging(anyString(), anyString(), any());
    }

    @Test
    void handleEvent_FirstUpload_SingleVersion_PublishesFirstTransformation() {
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        mockGetDocument(contentType, STAGED, List.of(NORMALIZATION));
        TransformationMessage expectedMessage = createTransformationMessage(NORMALIZATION, sourceBucket, contentType);

        var testMono = transformationService.handleS3Event(createS3Event(OBJECT_CREATED_PUT_EVENT));

        StepVerifier.create(testMono).verifyComplete();
        verify(s3Service).listObjectVersions(FILE_KEY, sourceBucket);
        verify(sqsService).send(any(), eq(expectedMessage));
    }

    @Test
    void handleEvent_TransformationOutputWithOkTag_LastTransformation_UploadsToFinalBucket() {
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        tagLatestVersion(sourceBucket, Tag.builder().key(TRANSFORMATION_TAG_PREFIX + SIGN).value(TRANSFORMATION_IN_PROGRESS).build());
        putObjectInBucketWithTags(FILE_KEY, sourceBucket, new byte[20], Tag.builder().key(TRANSFORMATION_TAG_PREFIX + SIGN).value(OK).build());
        mockGetDocument(contentType, STAGED, List.of(NORMALIZATION, SIGN));

        var testMono = transformationService.handleS3Event(createS3Event(OBJECT_CREATED_PUT_EVENT));

        StepVerifier.create(testMono).verifyComplete();
        verify(s3Service, times(1)).listObjectVersions(FILE_KEY, sourceBucket);
        verify(sqsService, never()).send(anyString(), any());
        verify(s3Service).putObject(eq(FILE_KEY), any(), eq(contentType), eq(pnSsConfig.getBucket().getHotName()));
    }

    @Test
    void handleEvent_OkTagOnTransformationOutput_PublishesNextTransformation() {
        String sourceBucket = pnSsConfig.getBucket().getStageName();
        String contentType = "application/pdf";
        tagLatestVersion(sourceBucket, Tag.builder().key(TRANSFORMATION_TAG_PREFIX + NORMALIZATION).value(TRANSFORMATION_IN_PROGRESS).build());
        putObjectInBucket(FILE_KEY, sourceBucket, new byte[20]);
        tagLatestVersion(sourceBucket, Tag.builder().key(TRANSFORMATION_TAG_PREFIX + NORMALIZATION).value(OK).build());
        mockGetDocument(contentType, STAGED, List.of(NORMALIZATION, SIGN));
        TransformationMessage expectedMessage = createTransformationMessage(SIGN, sourceBucket, contentType);

        var testMono = transformationService.handleS3Event(createS3Event(OBJECT_TAGGING_PUT_EVENT));

        StepVerifier.create(testMono).verifyComplete();
        verify(s3Service, never()).listObjectVersions(anyString(), anyString());
        verify(sqsService).send(any(), eq(expectedMessage));
    }

    private void tagLatestVersion(String bucket, Tag... tags) {
        s3TestClient.putObjectTagging(builder -> builder.key(FILE_KEY).bucket(bucket).tagging(Tagging.builder().tagSet(tags).build()));
    }

    private void putObjectInBucketWithTags(String key, String bucketName, byte[] fileBytes, Tag... tags) {
        s3TestClient.putObject(PutObjectRequest.builder()
                        .key(key)
                        .bucket(bucketName)
                        .contentMD5(new String(Base64.encodeBase64(DigestUtils.md5(fileBytes))))
                        .tagging(Tagging.builder().tagSet(tags).build())
                        .expires(Instant.now().plus(Duration.ofDays(1))).build(),
                RequestBody.fromBytes(fileBytes));
    }



    private void mockGetObjectTaggingSortedByKey(String bucket, Tag... tags) {
        List<Tag> tagSet = Stream.of(tags).sorted(Comparator.comparing(Tag::key)).toList();
        doReturn(Mono.just(GetObjectTaggingResponse.builder().tagSet(tagSet).build())).when(s3Service).getObjectTagging(FILE_KEY, bucket);
    }

    private Mono<Void> invokeHandleNextTransformation(String tagKey, String fileKey, String sourceBucket, List<String> transformations, String contentType) {
        return ReflectionTestUtils.invokeMethod(transformationService, "handleNextTransformation", tagKey, fileKey, sourceBucket, transformations, contentType);
    }

    private TransformationMessage createTransformationMessage(String transformationType, String bucketName, String contentType, String fileKey) {
        it.pagopa.pn.safestorage.generated.openapi.server.v1.dto.TransformationMessage transformationMessage = new it.pagopa.pn.safestorage.generated.openapi.server.v1.dto.TransformationMessage();
        transformationMessage.setFileKey(fileKey);
        transformationMessage.setTransformationType(transformationType);
        transformationMessage.setBucketName(bucketName);
        transformationMessage.setContentType(contentType);
        return transformationMessage;
    }

    private TransformationMessage createTransformationMessage(String transformationType, String bucketName, String contentType) {
        return createTransformationMessage(transformationType, bucketName, contentType, FILE_KEY);
    }

    void mockGetDocument(String contentType, String documentState, List<String> transformations) {
        var documentType1 = new DocumentType().statuses(Map.ofEntries(Map.entry(PRELOADED, new CurrentStatus())))
                .tipoDocumento(DocTypesConstant.PN_AAR)
                .checksum(DocumentType.ChecksumEnum.MD5);
        var document = new DocumentResponseDocument().documentType(documentType1);
        document.setDocumentKey(FILE_KEY);
        document.setContentType(contentType);
        document.getDocumentType().setTransformations(transformations);
        document.setDocumentState(documentState);
        var documentResponse = new DocumentResponse().document(document);

        when(documentClientCall.getDocument(anyString())).thenReturn(Mono.just(documentResponse));
        when(documentClientCall.patchDocument(anyString(), anyString(), anyString(), any(DocumentChanges.class))).thenReturn(Mono.just(documentResponse));
    }

    void mockSignCalls() {
        PnSignDocumentResponse pnSignDocumentResponse = new PnSignDocumentResponse();
        pnSignDocumentResponse.setSignedDocument(new byte[10]);

        PnSignDocumentResponse zipSignResponse = new PnSignDocumentResponse();
        try {
            zipSignResponse.setSignedDocument(buildValidP7m(new byte[10]));
        } catch (Exception e) {
            throw new RuntimeException("Failed to build test CAdES p7m", e);
        }

        when(pnSignProviderService.signPdfDocument(any(), anyBoolean())).thenReturn(Mono.just(pnSignDocumentResponse));
        when(pnSignProviderService.signXmlDocument(any(), anyBoolean())).thenReturn(Mono.just(pnSignDocumentResponse));
        when(pnSignProviderService.pkcs7Signature(any(), anyBoolean())).thenReturn(Mono.just(zipSignResponse));
    }

    private byte[] buildValidP7m(byte[] content) throws Exception {
        if (java.security.Security.getProvider("BC") == null) {
            java.security.Security.addProvider(new BouncyCastleProvider());
        }
        java.security.KeyPairGenerator kpg = java.security.KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        java.security.KeyPair kp = kpg.generateKeyPair();
        long now = System.currentTimeMillis();
        java.security.cert.X509Certificate cert = new JcaX509CertificateConverter()
                .setProvider("BC")
                .getCertificate(
                    new JcaX509v3CertificateBuilder(
                        new javax.security.auth.x500.X500Principal("CN=test"),
                        java.math.BigInteger.ONE,
                        new java.util.Date(now - 1000),
                        new java.util.Date(now + 86400000),
                        new javax.security.auth.x500.X500Principal("CN=test"),
                        kp.getPublic()
                    ).build(new JcaContentSignerBuilder("SHA256withRSA").setProvider("BC").build(kp.getPrivate()))
                );
        CMSSignedDataGenerator gen = new CMSSignedDataGenerator();
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").setProvider("BC").build(kp.getPrivate());
        gen.addSignerInfoGenerator(
            new JcaSignerInfoGeneratorBuilder(
                new JcaDigestCalculatorProviderBuilder().setProvider("BC").build()
            ).build(signer, cert)
        );
        gen.addCertificates(new JcaCertStore(List.of(cert)));
        return gen.generate(new CMSProcessableByteArray(content), true).getEncoded();
    }

    void verifyPnSignProviderCalls(String contentType, boolean marcatura) {
        switch (contentType) {
            case "application/pdf" -> verify(pnSignProviderService, times(1)).signPdfDocument(any(), eq(marcatura));
            case "application/xml" -> verify(pnSignProviderService, times(1)).signXmlDocument(any(), eq(marcatura));
            case "other" -> verify(pnSignProviderService, times(1)).pkcs7Signature(any(), eq(marcatura));
        }
    }

    private void putObjectInBucket(String key, String bucketName, byte[] fileBytes) {
        s3TestClient.putObject(PutObjectRequest.builder()
                        .key(key)
                        .bucket(bucketName)
                        .contentMD5(new String(Base64.encodeBase64(DigestUtils.md5(fileBytes))))
                        .expires(Instant.now().plus(Duration.ofDays(1))).build(),
                RequestBody.fromBytes(fileBytes));
    }

    private void deleteObjectInBucket(String key, String bucketName) {
        ListObjectVersionsResponse response = s3TestClient.listObjectVersions(ListObjectVersionsRequest.builder().prefix(key).bucket(bucketName).build());
        response.versions().forEach(version -> s3TestClient.deleteObject(DeleteObjectRequest.builder().bucket(bucketName).key(version.key()).versionId(version.versionId()).build()));
        response.deleteMarkers().forEach(deleteMarker -> s3TestClient.deleteObject(DeleteObjectRequest.builder().bucket(bucketName).key(deleteMarker.key()).versionId(deleteMarker.versionId()).build()));
    }

    private S3EventNotificationMessage createS3Event(String eventName, String fileKey) {
        S3Object s3Object = S3Object.builder().key(fileKey).build();
        S3EventNotificationDetail detail = S3EventNotificationDetail.builder()
                .object(s3Object)
                .reason(eventName.equals(OBJECT_CREATED_PUT_EVENT) ? PUT_OBJECT_REASON : null)
                .build();
        return S3EventNotificationMessage.builder().detailType(eventName).eventNotificationDetail(detail).build();
    }

    private S3EventNotificationMessage createS3Event(String eventName) {
        return createS3Event(eventName, FILE_KEY);
    }

    private static Stream<Arguments> provideSignAndTimemarkArgs() {
        return Stream.of(Arguments.of(SIGN_AND_TIMEMARK, true), Arguments.of(SIGN, false));
    }

    static Stream<Arguments> handleNextTransformationArgs() {
        List<String> chain = List.of(RASTERIZATION, NORMALIZATION, DUMMY, SIGN_AND_TIMEMARK);
        return chain.stream().map(current -> Arguments.of(chain, current));
    }




}