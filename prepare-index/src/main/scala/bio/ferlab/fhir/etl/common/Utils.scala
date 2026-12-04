package bio.ferlab.fhir.etl.common

import bio.ferlab.fhir.etl.common.OntologyUtils._
import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.functions.{when, _}
import org.apache.spark.sql.types.{ArrayType, StringType, StructField, StructType}

object Utils {

  /** Type of the multi-valued `race` / `ethnicity` structs built by import-task's `extractMultiValueDemographicStruct`.
    */
  val MultiValueDemographicsType: StructType = StructType(
    Seq(
      StructField("code", ArrayType(StringType)),
      StructField("display", ArrayType(StringType)),
      StructField(
        "collect_method",
        StructType(Seq(StructField("code", StringType), StructField("display", StringType)))
      ),
      StructField("another_category", ArrayType(StringType))
    )
  )

  implicit class DataFrameOperations(df: DataFrame) {

    def withDatasetColumn: DataFrame = {
      val hasLegacyDataset = df.schema.find(_.name == "dataset").exists(_.dataType == StringType)
      val datasets =
        if (hasLegacyDataset) coalesce(col("datasets"), when(col("dataset").isNotNull, array(col("dataset"))))
        else col("datasets")
      df.withColumn("dataset", datasets).drop("datasets")
    }

    /** Maps import-task's multi-valued `races` / `ethnicities` back to the indexed `race` / `ethnicity` (CQDG-1725).
      * Partitions written before that still only hold the legacy single-valued `race` struct, which is wrapped into
      * arrays, and the legacy `ethnicity` string (deprecated QCEthnicity), which is not indexed anymore.
      */
    def withMultiValueDemographicColumns: DataFrame = {
      def hasColumn(name: String): Boolean = df.columns.contains(name)
      def asArray(value: Column): Column = filter(array(value), v => v.isNotNull)

      val hasLegacyRace = df.schema
        .find(_.name == "race")
        .exists(_.dataType match {
          case s: StructType => s.find(_.name == "code").exists(_.dataType == StringType)
          case _             => false
        })
      val legacyRace =
        when(
          col("race").isNotNull,
          struct(
            asArray(col("race.code")).as("code"),
            asArray(col("race.display")).as("display"),
            col("race.collect_method").as("collect_method"),
            asArray(col("race.another_category")).as("another_category")
          )
        )
      val nullDemographics = lit(null).cast(MultiValueDemographicsType)

      val race = (hasColumn("races"), hasLegacyRace) match {
        case (true, true)   => coalesce(col("races"), legacyRace)
        case (true, false)  => col("races")
        case (false, true)  => legacyRace
        case (false, false) => nullDemographics
      }
      val ethnicity = if (hasColumn("ethnicities")) col("ethnicities") else nullDemographics

      df.withColumn("race", race)
        .withColumn("ethnicity", ethnicity)
        .drop("races", "ethnicities")
    }

    def addStudy(studyDf: DataFrame): DataFrame = {
      val requiredStudyCols =
        Seq("study_code", "name", "population", "domain", "data_access_codes", "access_authority", "programs")
      val cols = studyDf.columns.filter(requiredStudyCols.contains(_))

      val refactorStudyDf = studyDf
        .withColumn("study", struct(cols.map(col): _*))
        .drop(studyDf.columns.filterNot(c => c == "study_id"): _*)

      df.join(refactorStudyDf, Seq("study_id"), "left_outer")
    }

    def filterRestricted(): DataFrame = {
      if (df.columns.contains("security")) {
        df.where(col("security") =!= "R")
      } else df
    }

    /** assume df is study, will add data Categories already on the study to the data category found on the files format
      * have to be [(data_Category_type, participant_count, file_count)]>
      *
      * @param dataCategoryCount
      *   : Data Categories and count based on DocumentReference
      */
    def combineDataCategoryFromFilesAndStudy(dataCategoryCount: DataFrame): DataFrame = {

      val deltaDataCategory = df
        .select("study_id", "data_categories")
        .withColumn("data_categories_exp", explode(col("data_categories")))
        .join(dataCategoryCount, Seq("study_id"), "left_outer")
        .filter(!array_contains(col("data_categories_from_files")("data_category"), col("data_categories_exp")))
        .withColumn(
          "data_categories",
          // must stay structurally identical to what fieldCount produces, both arrays are concatenated below
          struct(
            col("data_categories_exp") as "data_category",
            lit(null).cast("integer") as "participant_count",
            lit(null).cast("integer") as "file_count"
          )
        )
        .groupBy("study_id")
        .agg(collect_set("data_categories") as "data_categories")

      dataCategoryCount
        .join(deltaDataCategory, Seq("study_id"), "left")
        .withColumn(
          "data_categories",
          when(isnull(col("data_categories")), col("data_categories_from_files"))
            .otherwise(concat(col("data_categories_from_files"), col("data_categories")))
        )
        .select("study_id", "data_categories")
    }

    def addParticipantWithBiospecimen(
        participantDf: DataFrame,
        biospecimenDF: DataFrame,
        sampleRegistration: DataFrame
    ): DataFrame = {
      val biospecimenWithSamples = biospecimenDF
        .addSamplesToBiospecimen(sampleRegistration)
        .withColumnRenamed("fhir_id", "biospecimen_id")

      val biospecimenIdWithParticipant = biospecimenWithSamples.addParticipants(participantDf)

      val biospecimenWithSamplesParticipant =
        biospecimenWithSamples.join(biospecimenIdWithParticipant, Seq("biospecimen_id"), "left_outer")

      val participantsWithBiospecimen = participantDf
        .addBiospecimen(biospecimenWithSamplesParticipant)

      val participantsWithBiospecimens = participantsWithBiospecimen
        .withColumn("participant", struct(participantsWithBiospecimen.columns.map(col): _*))
        .drop(participantsWithBiospecimen.columns.filterNot(Seq("participant", "participant_id").contains): _*)

      val filesWithParticipants = df
        .join(participantsWithBiospecimens, Seq("participant_id"), "inner")
        .drop("participant_id")
        .withColumn(
          "participant",
          col("participant").withField(
            "biospecimens",
            filter(col("participant.biospecimens"), b => array_contains(col("biospecimen_reference"), b("sample_id")))
          )
        )

      filesWithParticipants
        .groupBy(filesWithParticipants.columns.filterNot(Seq("participant").contains) map col: _*)
        .agg(collect_list("participant") as "participants")
    }

    def addSamplesToBiospecimen(samplesDf: DataFrame): DataFrame = {
      val samplesGrouped = samplesDf
        .withColumnRenamed("fhir_id", "sample_id")
        .withColumn("sample_2_id", col("sample_id")) // doubling sample_id portal use
        .withColumnRenamed("parent", "fhir_id")

      df.join(samplesGrouped, Seq("fhir_id", "subject", "study_id"), "left_outer")
    }

    def addBiospecimen(biospecimenDf: DataFrame): DataFrame = {
      val groupColumns = Seq("subject", "study_id")

      val biospecimenGrouped = biospecimenDf
        .groupBy(groupColumns.head, groupColumns.tail: _*)
        .agg(
          collect_list(struct(biospecimenDf.columns.filterNot(groupColumns.contains).map(col): _*)) as "biospecimens"
        )
        .withColumnRenamed("subject", "participant_id")

      df.join(biospecimenGrouped, Seq("participant_id", "study_id"), "left_outer")
    }

    def addParticipants(participantDf: DataFrame): DataFrame = {
      val biospecimenRenamedDf = df
        .withColumnRenamed("subject", "participant_id")

      val participantGroupedDF = participantDf
        .withColumn("participant", struct(participantDf.columns.map(col): _*))
        .drop(participantDf.columns.filterNot(s => s.equals("participant_id")): _*)

      biospecimenRenamedDf
        .join(participantGroupedDF, Seq("participant_id"), "left_outer")
        .drop(biospecimenRenamedDf.columns.filterNot(_.equals("biospecimen_id")): _*)
    }

    def joinNcitTerms(ncitTerms: DataFrame, targetCol: String): DataFrame = {
      val columns = df.columns
      val hasDisplay = df.schema(targetCol).dataType match {
        case s: StructType => s.fieldNames.contains("display")
        case _             => false
      }

      val displayCol = if (hasDisplay) col(targetCol)("display") else lit(null)

      df.join(ncitTerms, col(s"$targetCol.code") === col("id"), "left_outer")
        .withColumn(
          targetCol,
          when(
            col("id").isNotNull && col("name").isNotNull,
            concat_ws(" ", col("name"), concat(lit("("), col("id"), lit(")")))
          )
            .otherwise(
              when(displayCol.isNotNull, displayCol)
                .otherwise(col(targetCol)("code"))
            )
        )
        .select(columns.map(col): _*)
    }

    def joinNcitTermsReplaceDisplay(ncitTerms: DataFrame, targetCol: String): DataFrame = {
      val columns = df.columns

      df.join(ncitTerms, col(s"$targetCol.code") === col("id"), "left_outer")
        .withColumn(
          targetCol,
          struct(
            col(targetCol)("code") as "code",
            col(targetCol)("text") as "text",
            when(
              col("id").isNotNull && col("name").isNotNull,
              concat_ws(" ", col("name"), concat(lit("("), col("id"), lit(")")))
            )
              .otherwise(
                when(col(targetCol)("display").isNotNull, col(targetCol)("display"))
                  .otherwise(col(targetCol)("code"))
              ) as "display"
          )
        )
        .select(columns.map(col): _*)
    }

    def addDiagnosisPhenotypes(
        phenotypeDF: DataFrame,
        diagnosesDF: DataFrame
    )(hpoTerms: DataFrame, mondoTerms: DataFrame, icdTerms: DataFrame): DataFrame = {
      val (observedPhenotypes, observedPhenotypesWithAncestors, phenotypes) = getTaggedPhenotypes(phenotypeDF, hpoTerms)

      val (diagnosis, mondoWithAncestors) = getDiagnosis(diagnosesDF, mondoTerms, icdTerms)

      df
        .join(diagnosis, col("fhir_id") === col("cqdg_participant_id"), "left_outer")
        .join(mondoWithAncestors, Seq("cqdg_participant_id"), "left_outer")
        .drop("cqdg_participant_id")
        .join(phenotypes, col("fhir_id") === col("cqdg_participant_id"), "left_outer")
        .join(observedPhenotypes, Seq("cqdg_participant_id"), "left_outer")
        .join(observedPhenotypesWithAncestors, Seq("cqdg_participant_id"), "left_outer")
        .drop("cqdg_participant_id")
        .withColumnRenamed("fhir_id", "participant_id")
    }

    def addCauseOfDeath(causeOfDeath: DataFrame): DataFrame = {
      val cleanCauseOfDeath = causeOfDeath
        .drop("study_id", "fhir_id")

      df
        .join(cleanCauseOfDeath, col("submitter_participant_ids") === col("fhir_id"), "left_outer")
        .drop("submitter_participant_ids")
    }

    def addSequencingExperiment(sequencingExperiment: DataFrame): DataFrame = {
      val sequencingExperimentClean = sequencingExperiment
        .withColumnRenamed("_for", "participant_id")
        .withColumnRenamed("fhir_id", "analysis_id")
        // is_paired_end is conditional, not required when analysis_type is Multi-omic or Other.
        // A null must stay null rather than falling through to "Unpaired Reads",
        // which would assert something untrue about the experiment.
        .withColumn(
          "type_of_sequencing",
          when(col("is_paired_end").isNull, lit(null).cast("string"))
            .when(col("is_paired_end"), lit("Paired Reads"))
            .otherwise(lit("Unpaired Reads"))
        )
        .drop("study_id", "is_paired_end")

      val seqExperimentByFile = sequencingExperimentClean
        .withColumn("all_files_exp", explode(col("analysis_files")))
        .groupBy("all_files_exp")
        .agg(
          collect_list(
            struct(
              struct(
                col("lab_aliquot_ids").as("lab_aliquot_ids"),
                col("ldm_sample_id").as("ldm_sample_id")
              ).as("sample"),
              struct(
                sequencingExperimentClean.columns
                  .filterNot(
                    Seq("participant_id", "all_files", "all_files_exp", "lab_aliquot_ids", "ldm_sample_id").contains
                  )
                  .map(e => col(e)): _*
              ).as("sequencing_experiment")
            )
          )(0) as "sequencing_experiment_struct"
        )
        .withColumn("sample", col("sequencing_experiment_struct")("sample"))
        .withColumn("sequencing_experiment", col("sequencing_experiment_struct")("sequencing_experiment"))
        .withColumn("fhir_id", col("all_files_exp")("file_id"))
        .drop("all_files_exp", "sequencing_experiment_struct")

      df.join(seqExperimentByFile, Seq("fhir_id"), "left_outer")
    }

    def addDiseaseStatus(diseaseStatus: DataFrame): DataFrame = {
      val cleanDiseaseStatus = diseaseStatus
        .drop("study_id", "fhir_id")
        .withColumnRenamed("disease_status", "is_affected")

      df
        .join(cleanDiseaseStatus, col("subject") === col("fhir_id"), "left_outer")
        .drop("subject")
    }

    /** Counts participants and files per value of `field`. A file is identified the same way as in the study
      * file_count, so that the file counts of all the values of `field` add up to the file_count of the study.
      */
    def fieldCount(field: String, countField: String): DataFrame = df
      .withColumn("files_exp", explode(col("files")))
      .na
      .drop(Seq(s"files_exp.$field"))
      .groupBy("study_id", s"files_exp.$field")
      .agg(
        size(collect_set(col("subject"))) as "participant_count",
        size(
          collect_set(
            struct(col("files_exp.file_name"), col("files_exp.file_format"), col("files_exp.file_id"))
          )
        ) as "file_count"
      )
      .groupBy("study_id")
      .agg(collect_list(struct(col(field), col("participant_count"), col("file_count"))) as countField)

    def addFilesWithBiospecimen(
        filesDf: DataFrame,
        biospecimensDf: DataFrame,
        seqExperiment: DataFrame,
        sampleRegistrationDF: DataFrame
    ): DataFrame = {
      val biospecimenGrouped = biospecimensDf.addSamplesGroupedToBiospecimen(sampleRegistrationDF)

      val filesWithSeqExp = filesDf.explodeFilesAndRemoveRalatedTo
        .addSequencingExperiment(seqExperiment)
        .withColumnRenamed("fhir_id", "file_id")
        .withColumn("file_2_id", col("file_id")) // Duplicate for UI use

      val filesWithBiospecimen = filesWithSeqExp
        .join(biospecimenGrouped, Seq("participant_id", "study_id"), "left_outer")

      val filesGroupedPerParticipant = filesWithBiospecimen
        .groupBy("participant_id", "study_id")
        .agg(
          collect_list(
            struct(
              filesWithBiospecimen.columns.filterNot(Seq("participant_id", "study_id").contains).map(col): _*
            )
          ) as "files"
        )

      df.join(filesGroupedPerParticipant, Seq("participant_id", "study_id"), "inner")
    }

    def filterFilesBiospecimensByReference(): DataFrame =
      df.withColumn(
        "files",
        transform(
          col("files"),
          file =>
            file.withField(
              "biospecimens",
              filter(file("biospecimens"), b => array_contains(file("biospecimen_reference"), b("sample_id")))
            )
        )
      )

    def explodeFilesAndRemoveRalatedTo: DataFrame = df
      .filter(!col("relates_to").isNotNull)
      .drop("relates_to")
      .withColumn("files_exp", explode(col("files")))
      .select("*", "files_exp.*")
      .drop("files_exp", "files")

    def addAssociatedDocumentRef(): DataFrame = {
      val filesExp = df
        .withColumn("files_exp", explode(col("files")))
        .withColumnRenamed("fhir_id", "file_id")

      // Filter out files like CRAI and TBI
      val filesParent = filesExp.filter(!col("relates_to").isNotNull).drop("relates_to")

      // CRAI and TBI files
      val filesRef = filesExp
        .filter(col("relates_to").isNotNull)
        .withColumn("related_file", struct(Seq("file_id", "files_exp.*").map(col): _*))
        .select("related_file", "relates_to")
        .withColumnRenamed("relates_to", "file_id")
        .withColumnRenamed("related_file", "relates_to")

      val filesWithRef = filesParent
        .join(filesRef, Seq("file_id"), "left_outer")

      val fileColumns = filesWithRef.select("files_exp.*").columns

      filesWithRef
        .select((filesWithRef.columns ++ fileColumns.map(c => s"files_exp.$c")).map(col): _*)
        .drop("files_exp", "files")
    }

    def addSamplesGroupedToBiospecimen(sampleRegistrationDF: DataFrame) = {
      val biospecimenWithSample = df
        .addSamplesToBiospecimen(sampleRegistrationDF)
        .withColumnRenamed("fhir_id", "biospecimen_id")

      biospecimenWithSample
        .withColumn(
          "biospecimen",
          struct(biospecimenWithSample.columns.filterNot(Seq("subject", "study_id").contains).map(col): _*)
        )
        .withColumnRenamed("subject", "participant_id")
        .select("participant_id", "study_id", "biospecimen")
        .groupBy("participant_id", "study_id")
        .agg(collect_list("biospecimen") as "biospecimens")
    }

    def addFiles(filesDf: DataFrame, seqExperiment: DataFrame): DataFrame = {
      val filesWithSeqExp = filesDf.explodeFilesAndRemoveRalatedTo
        .addSequencingExperiment(seqExperiment)
        .withColumnRenamed("participant_id", "subject")
        .withColumnRenamed("fhir_id", "file_id")
        .withColumn("file_2_id", col("file_id"))

      val filesWithSeqExpGrouped = filesWithSeqExp
        .groupBy("subject", "study_id")
        .agg(
          collect_list(
            struct(filesWithSeqExp.columns.filterNot(Seq("subject", "study_id").contains) map col: _*)
          ) as "files"
        )

      df.join(filesWithSeqExpGrouped, Seq("subject", "study_id"), "inner")
    }

    def addFilesBySample(filesDf: DataFrame, seqExperiment: DataFrame): DataFrame = {
      val filesWithSeqExp = filesDf.explodeFilesAndRemoveRalatedTo
        .addSequencingExperiment(seqExperiment)
        .withColumnRenamed("participant_id", "subject")
        .withColumnRenamed("fhir_id", "file_id")
        .withColumn("file_2_id", col("file_id"))

      val fileColumns = filesWithSeqExp.columns.filterNot(Seq("subject", "study_id").contains)

      // Keeps the same set of samples as before: only those of participants with files
      val subjectsWithFiles = filesWithSeqExp.select("subject", "study_id").distinct()

      val filesPerSample = filesWithSeqExp
        .withColumn("sample_id", explode(array_distinct(col("biospecimen_reference"))))
        .groupBy("sample_id", "study_id")
        .agg(collect_list(struct(fileColumns map col: _*)) as "files")

      val emptyFiles = array().cast(filesPerSample.schema("files").dataType)

      df.join(subjectsWithFiles, Seq("subject", "study_id"), "inner")
        .join(filesPerSample, Seq("sample_id", "study_id"), "left_outer")
        .withColumn("files", coalesce(col("files"), emptyFiles))
    }

    def addDataSetToStudy(filesDf: DataFrame, participants: DataFrame, tasks: DataFrame): DataFrame = {
      val filesWithTaskAndParticipants = filesDf
        .addSequencingExperiment(tasks)
        .explodeFilesAndRemoveRalatedTo
        .join(participants, Seq("participant_id", "study_id"), "inner")
        .select(
          col("study_id"),
          explode(col("dataset")) as "dataset",
          col("data_type"),
          col("sequencing_experiment"),
          col("fhir_id"),
          col("participant_id")
        )
        .groupBy("study_id", "dataset")
        .agg(
          collect_set("data_type") as "data_types",
          array_distinct(
            flatten(collect_set("sequencing_experiment.experimental_strategies_1"))
          ) as "experimental_strategies_1",
          size(collect_set("fhir_id")) as "file_count",
          size(collect_set("participant_id")) as "participant_count"
        )

      val studyExpDS = df
        .select("study_id", "data_sets")
        .withColumn("data_sets_exp", explode(col("data_sets")))
        .withColumn("dataset", col("data_sets_exp")("name"))
        .withColumn("dataset_desc", col("data_sets_exp")("description"))

      studyExpDS
        .join(filesWithTaskAndParticipants, Seq("study_id", "dataset"), "left_outer")
        .withColumn(
          "dataset",
          struct(
            col("dataset") as "name",
            col("dataset_desc") as "description",
            col("data_types"),
            col("experimental_strategies_1"),
            col("file_count"),
            col("participant_count")
          )
        )
        .select("study_id", "dataset")
        .groupBy("study_id")
        .agg(collect_list("dataset") as "datasets")
    }

    def addParticipant(participantsDf: DataFrame): DataFrame = {
      val reformatParticipant: DataFrame = participantsDf
        .withColumn("participant", struct(participantsDf.columns.map(col): _*))
        .withColumnRenamed("participant_id", "subject")
        .select("subject", "participant")

      df.join(reformatParticipant, Seq("subject"), "inner")
    }

    def expStrategiesCountPerStudy(taskDf: DataFrame, filesDf: DataFrame): DataFrame = {
      val cleanFilesDF = filesDf
        .select("study_id", "fhir_id", "files")
        .withColumn("file", explode(col("files")))
        .withColumnRenamed("fhir_id", "pivot")
        .drop("files")

      val cleanTask = taskDf
        .withColumn("pivot", explode(col("analysis_files")))
        .withColumn("pivot", col("pivot")("file_id"))

      val experimentalStrategiesCount = cleanTask
        .join(cleanFilesDF, Seq("pivot", "study_id"), "inner")
        .withColumn("experimental_strategy_1", explode(col("experimental_strategies_1")))
        .groupBy("study_id", "experimental_strategy_1")
        .agg(size(collect_set(col("file")("file_name"))) as "file_count")
        .groupBy("study_id")
        .agg(collect_list(struct(col("experimental_strategy_1"), col("file_count"))) as "experimental_strategies_1")

      df.join(experimentalStrategiesCount, Seq("study_id"), "left_outer")
    }

    def addFamily(familyDf: DataFrame, familyRelationshipDf: DataFrame): DataFrame = {
      val explodedFamilyDF = familyDf
        .withColumn("family_members_exp", explode(col("family_members")))
        .drop("study_id")

      val wholeFamilyDf = familyRelationshipDf
        .join(explodedFamilyDF, col("family_members_exp") === col("submitter_participant_id"), "left_outer")
        .withColumnRenamed("internal_family_id", "family_id")
        .withColumnRenamed("submitter_participant_id", "participant_id")

      val participantIsAffectedDf = df.select("participant_id", "submitter_participant_id", "is_affected")

      val isProbandDf = familyRelationshipDf
        .select("submitter_participant_id", "relationship_to_proband")
        .withColumn("is_a_proband", when(col("relationship_to_proband") === "Proband", lit(true)).otherwise(lit(false)))
        .drop("relationship_to_proband")

      val familyWithGroup = wholeFamilyDf
        .join(participantIsAffectedDf, Seq("participant_id"), "left_outer")
        .groupBy("study_id", "family_id", "submitter_family_id")
        .agg(
          collect_list(
            struct(
              col("participant_id"),
              col("submitter_participant_id"),
              col("focus_participant_id"),
              col("relationship_to_proband"),
              col("family_id"),
              col("family_type"),
              col("submitter_family_id"),
              col("is_affected")
            )
          ) as "family_relationships",
          first(col("family_members")) as "family_members"
        )
        .withColumn("family_members_exp", explode(col("family_members")))
        .join(isProbandDf, col("submitter_participant_id") === col("family_members_exp"))
        .drop("submitter_participant_id", "family_members", "study_id", "family_id", "submitter_family_id")

      val participantFamilyRelDf =
        wholeFamilyDf
          .select("participant_id", "relationship_to_proband", "family_id", "family_type")

      df
        .join(familyWithGroup, col("participant_id") === col("family_members_exp"), "left_outer")
        .join(participantFamilyRelDf, Seq("participant_id"), "left_outer")
        .drop("family_members_exp")
    }
  }
}
