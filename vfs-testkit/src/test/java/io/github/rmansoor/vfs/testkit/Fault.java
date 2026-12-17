package io.github.rmansoor.vfs.testkit;

/** A deliberate defect of a provider, and the kit test that must notice it. */
enum Fault {
  /** No defect: the control run. */
  NONE(""),
  OVERWRITE_IGNORED("write_refusesToReplaceWithoutOverwrite"),
  CONDITIONAL_CREATE_NOT_ATOMIC("conditionalCreate_isAtomicWhenDeclared"),
  PAGE_TOKEN_DROPPED("listing_pagesPastOneThousandEntries"),
  LIMIT_IGNORED("listing_pagesPastOneThousandEntries"),
  FOREIGN_TOKEN_ACCEPTED("listing_aForeignTokenIsRefused"),
  UNSORTED_LISTING("listing_showsDirectChildrenInOrder"),
  ENTRY_PATH_NOT_FROM_ROOT("listing_showsDirectChildrenInOrder"),
  GLOB_HIDES_FOLDERS("listing_globFiltersFilesAndKeepsFolders"),
  SECRET_IN_MESSAGE("credentials_wrongSecretsAreAccessDeniedWithoutLeaking"),
  SECRET_IN_CAUSE("credentials_wrongSecretsAreAccessDeniedWithoutLeaking"),
  SECRET_IN_STACK_TRACE_CAUSE_OF_CAUSE("credentials_wrongSecretsAreAccessDeniedWithoutLeaking"),
  SECRET_IN_SUPPRESSED_EXCEPTION("credentials_wrongSecretsAreAccessDeniedWithoutLeaking"),
  WRONG_SECRET_ACCEPTED("credentials_wrongSecretsAreAccessDeniedWithoutLeaking"),
  DENIED_IS_UNAVAILABLE("credentials_wrongSecretsAreAccessDeniedWithoutLeaking"),
  SECRET_IN_PROBLEMS("provider_problemsFindsMistakesAndNamesNoValue"),
  SECRET_IN_NOT_FOUND("read_missingAndFolders"),
  DELETE_RECURSIVE("delete_aFolderWithEntriesIsNotEmpty"),
  DELETE_ROOT_ALLOWED("root_isNotAFile"),
  READ_MISSING_IS_EMPTY("read_missingAndFolders"),
  EMPTY_FILE_HAS_UNKNOWN_SIZE("roundTrip_emptyFile"),
  MODIFIED_TIME_MISSING("stat_fileHasSizeAndModifiedTime"),
  WRITE_CLOSES_INPUT("write_readsTheStreamToTheEndAndDoesNotCloseIt"),
  WRITE_TRUNCATES_LARGE_FILES("roundTrip_multiMegabyteWithAndWithoutLength"),
  WRITE_TRUNCATES_HUGE_FILES("largeFile_hundredMegabytesRoundTrip"),
  PREFIX_JOIN_ERROR_BECOMES_NOT_FOUND("paths_aPrefixAndAPathTooLongTogetherAreInvalid"),
  CLOSE_IGNORED("close_endsTheClient"),
  COPY_DECLARED_BUT_UNSUPPORTED("copy_followsTheDeclaredCapability"),
  COPY_WORKS_BUT_UNDECLARED("copy_followsTheDeclaredCapability"),
  NATIVE_FOLDERS_DECLARED_BUT_NOT_KEPT("folders_nativeFoldersPersistWhenEmpty"),
  NATIVE_FOLDERS_KEPT_BUT_UNDECLARED("folders_prefixFoldersExistWhileTheyHaveEntries"),
  MKDIR_OVER_FILE_ALLOWED("folders_mkdirIsIdempotentAndRefusesAFile"),
  EXISTS_THROWS_FOR_MISSING("exists_filesFoldersAndNothing"),
  CLIENT_NOT_THREAD_SAFE("threads_oneClientServesManyThreads"),
  MAX_SIZE_DECLARED_BUT_IGNORED("write_aFileOverTheMaximumSizeIsUnsupported"),
  NAMES_ARE_FOLDED_TO_ASCII("names_unicodeSpacesAndPunctuationRoundTrip"),
  PARENT_FOLDERS_NOT_CREATED("write_createsTheFoldersAboveTheFile"),
  FAILING_INPUT_IS_NOT_UNAVAILABLE("write_aFailingInputIsUnavailable"),
  OVERWRITE_OF_FOLDER_ALLOWED("write_overAFolderIsAlreadyExists"),
  FOREIGN_CONNECTION_ACCEPTED("provider_refusesAConnectionOfAnotherType"),
  PROBE_FAILS("probe_succeedsOnTheEmptyRoot"),
  OVERWRITE_KEEPS_OLD_TAIL("roundTrip_allByteValuesAndShrinkingOverwrite"),
  DELETE_MISSING_IS_SILENT("delete_missingIsNotFound"),
  DELETE_DOES_NOTHING("delete_removesAFile"),
  LIST_MISSING_FOLDER_IS_EMPTY("listing_missingFolderAndFileAreNotFound"),
  /** A missing folder is reported as a missing bucket or container. */
  MISSING_FOLDER_IS_A_MISSING_CONTAINER("listing_missingFolderAndFileAreNotFound"),
  /** A missing bucket or container is reported as a missing path, so a caller would wait for a write to create it. */
  MISSING_CONTAINER_IS_A_MISSING_PATH("listing_aMissingContainerIsNotFoundOfTheContainer"),
  DOT_NAMES_HIDDEN_IN_LISTINGS("paths_namesWithDotsAndDashesAreOrdinary"),
  NO_AUTH_METHODS("provider_describesItself"),
  ROOT_STAT_IS_NOT_FOUND("root_statIsAFolder"),
  WRITE_REPORTS_WRONG_SIZE("roundTrip_smallFile"),
  /** A write whose stream ends before the announced length is published as complete. */
  TRUNCATED_STREAM_PUBLISHED("write_truncatedStreamIsRejected"),
  /** A stream longer than announced is cut to the announced length and published as complete. */
  LONGER_STREAM_CUT("write_longerStreamIsRejected"),
  /** An empty page with a token is taken for a missing folder. */
  EMPTY_PAGE_MEANS_MISSING("quirk_anEmptyFirstPageWithATokenHidesNothing"),
  /** A failure in the middle of a read carries the secret. */
  READ_FAILURE_SHOWS_SECRET("quirk_aReadThatFailsMidStreamShowsNoSecret"),
  NULL_CONTENT_TYPE_FAILS("write_acceptsAMediaTypeOrNone"),
  /** Not a defect of the provider but of the test that uses the kit: a secret too short to look for. */
  BLANK_ERROR_MESSAGE("read_missingAndFolders"),
  TEST_SECRET_TOO_SHORT("probe_succeedsOnTheEmptyRoot"),
  /** The test's "wrong" secrets are the right ones. */
  WRONG_SECRETS_ARE_THE_RIGHT_ONES("credentials_wrongSecretsAreAccessDeniedWithoutLeaking");

  /** The name of the kit test method that must fail when the fault is present. */
  final String caughtBy;

  Fault(String caughtBy) {
    this.caughtBy = caughtBy;
  }
}
