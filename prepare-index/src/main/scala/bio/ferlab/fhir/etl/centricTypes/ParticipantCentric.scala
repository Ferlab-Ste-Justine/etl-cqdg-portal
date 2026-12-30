package bio.ferlab.fhir.etl.centricTypes

import bio.ferlab.datalake.commons.config.{Configuration, DatasetConf}
import bio.ferlab.datalake.spark3.etl.v2.ETL
import bio.ferlab.datalake.spark3.implicits.DatasetConfImplicits.DatasetConfOperations
import bio.ferlab.fhir.etl.common.Utils._
import org.apache.spark.sql.functions.col
import org.apache.spark.sql.{DataFrame, SparkSession}

import java.time.LocalDateTime

class ParticipantCentric(studyIds: List[String])(implicit configuration: Configuration) extends ETL {

  override val mainDestination: DatasetConf = conf.getDataset("es_index_participant_centric")
  val simple_participant: DatasetConf = conf.getDataset("simple_participant")
  val normalized_drs_document_reference: DatasetConf = conf.getDataset("normalized_document_reference")
  val normalized_sequencing_experiment: DatasetConf = conf.getDataset("normalized_task")
  val normalized_biospecimen: DatasetConf = conf.getDataset("normalized_biospecimen")
  val normalized_sample_registration: DatasetConf = conf.getDataset("normalized_sample_registration")
  val es_index_study_centric: DatasetConf = conf.getDataset("es_index_study_centric")
  val ncit_terms: DatasetConf = conf.getDataset("ncit_terms")

  override def extract(
      lastRunDateTime: LocalDateTime = minDateTime,
      currentRunDateTime: LocalDateTime = LocalDateTime.now()
  )(implicit spark: SparkSession): Map[String, DataFrame] = {
    (Seq(
      simple_participant,
      normalized_drs_document_reference,
      normalized_biospecimen,
      normalized_sequencing_experiment,
      normalized_sample_registration,
      es_index_study_centric
    )
      .map(ds => ds.id -> ds.read.where(col("study_id").isin(studyIds: _*))) ++
      Seq(ncit_terms.id -> ncit_terms.read)).toMap
  }

  override def transform(
      data: Map[String, DataFrame],
      lastRunDateTime: LocalDateTime = minDateTime,
      currentRunDateTime: LocalDateTime = LocalDateTime.now()
  )(implicit spark: SparkSession): Map[String, DataFrame] = {
    val documentReferenceDF = data(normalized_drs_document_reference.id).withDatasetColumn

    val patientDF = data(simple_participant.id).drop("study")

    val biospecimenDF = data(normalized_biospecimen.id)
      .joinNcitTerms(data(ncit_terms.id), "biospecimen_tissue_source")
      .joinNcitTerms(data(ncit_terms.id), "cancer_biospecimen_type")
      .joinNcitTermsReplaceDisplay(data(ncit_terms.id), "tumor_histological_type")
      .joinNcitTermsReplaceDisplay(data(ncit_terms.id), "cancer_anatomic_location")

    val sampleRegistrationDF =
      data(normalized_sample_registration.id)
        .joinNcitTerms(data(ncit_terms.id), "sample_type")
        .joinNcitTerms(data(ncit_terms.id), "sample_source_fraction")

    // All biospecimens/samples of the participant, independent of its files: a sample without any file of its own
    // must stay listed on the participant.
    val participantBiospecimens = biospecimenDF.addSamplesGroupedToBiospecimen(sampleRegistrationDF)

    val transformedParticipant =
      patientDF
        .addStudy(data(es_index_study_centric.id))
        .addFilesWithBiospecimen(
          documentReferenceDF,
          biospecimenDF,
          data(normalized_sequencing_experiment.id),
          sampleRegistrationDF
        )
        .join(participantBiospecimens, Seq("participant_id", "study_id"), "left_outer")
        .filterFilesBiospecimensByReference()
        .withColumn("participant_2_id", col("participant_id")) // copy column/ front-end requirements

    Map(mainDestination.id -> transformedParticipant)
  }
}
