package bio.ferlab.fhir.etl.centricTypes

import bio.ferlab.datalake.commons.config.{Configuration, DatasetConf}
import bio.ferlab.datalake.spark3.etl.v2.ETL
import bio.ferlab.datalake.spark3.implicits.DatasetConfImplicits.DatasetConfOperations
import bio.ferlab.fhir.etl.common.Utils._
import org.apache.spark.sql.functions.col
import org.apache.spark.sql.{DataFrame, SparkSession}

import java.time.LocalDateTime

class BiospecimenCentric(studyIds: List[String])(implicit configuration: Configuration) extends ETL {

  override val mainDestination: DatasetConf = conf.getDataset("es_index_biospecimen_centric")
  val normalized_biospecimen: DatasetConf = conf.getDataset("normalized_biospecimen")
  val normalized_drs_document_reference: DatasetConf = conf.getDataset("normalized_document_reference")
  val normalized_sequencing_experiment: DatasetConf = conf.getDataset("normalized_task")
  val normalized_sample_registration: DatasetConf = conf.getDataset("normalized_sample_registration")
  val simple_participant: DatasetConf = conf.getDataset("simple_participant")
  val es_index_study_centric: DatasetConf = conf.getDataset("es_index_study_centric")
  val es_index_file_centric: DatasetConf = conf.getDataset("es_index_file_centric")
  val ncit_terms: DatasetConf = conf.getDataset("ncit_terms")

  override def extract(
      lastRunDateTime: LocalDateTime = minDateTime,
      currentRunDateTime: LocalDateTime = LocalDateTime.now()
  )(implicit spark: SparkSession): Map[String, DataFrame] = {

    (Seq(
      normalized_biospecimen,
      normalized_drs_document_reference,
      simple_participant,
      es_index_study_centric,
      normalized_sequencing_experiment,
      normalized_sample_registration,
      es_index_file_centric
    )
      .map(ds =>
        ds.id ->
          ds.read.where(col("study_id").isin(studyIds: _*))
      ) ++
      Seq(ncit_terms.id -> ncit_terms.read)).toMap
  }

  override def transform(
      data: Map[String, DataFrame],
      lastRunDateTime: LocalDateTime = minDateTime,
      currentRunDateTime: LocalDateTime = LocalDateTime.now()
  )(implicit spark: SparkSession): Map[String, DataFrame] = {
    val documentReferenceDF = data(normalized_drs_document_reference.id).withDatasetColumn

    val biospecimenDF = data(normalized_biospecimen.id)

    val transformedBiospecimen =
      biospecimenDF
        .joinNcitTerms(data(ncit_terms.id), "biospecimen_tissue_source")
        .joinNcitTerms(data(ncit_terms.id), "cancer_biospecimen_type")
        .joinNcitTermsReplaceDisplay(data(ncit_terms.id), "cancer_anatomic_location")
        .joinNcitTermsReplaceDisplay(data(ncit_terms.id), "tumor_histological_type")
        .addStudy(data(es_index_study_centric.id))
        .addParticipant(data(simple_participant.id))
        .addSamplesToBiospecimen(
          data(normalized_sample_registration.id)
            .joinNcitTerms(data(ncit_terms.id), "sample_type")
            .joinNcitTerms(data(ncit_terms.id), "sample_source_fraction")
        )
        .addFilesBySample(documentReferenceDF, data(normalized_sequencing_experiment.id))
        .withColumnRenamed("fhir_id", "biospecimen_id")
        .drop("subject")
        .withColumn("study_code", col("study.study_code"))
        .withColumn("sample_2_id", col("sample_id")) // copy column/ front-end requirements

    Map(mainDestination.id -> transformedBiospecimen)
  }
}
